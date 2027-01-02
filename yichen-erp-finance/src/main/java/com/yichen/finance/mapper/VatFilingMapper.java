package com.yichen.finance.mapper;

import lombok.Data;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 增值税申报底稿取数（M147，设计见 {@code docs/vat-filing-design.md}）。
 *
 * <p>finance 不依赖 sales / purchase 模块，所以附表（分税率）直接 SQL 读四张单据行表
 * —— 与 M41 {@code ProductionBackfillMapper}、M40 {@code InventoryCostMapper}、M73 {@code ImpairmentMapper} 同款做法。
 *
 * <p><b>三个刻意的写法</b>（改之前先看设计文档）：</p>
 * <ul>
 *   <li><b>结转类凭证的排除清单必须写在 SQL 里</b>（D5，M149 落地）：
 *       {@code PERIOD_CLOSING}（期末结转损益）不涉 2221；{@code VAT_TRANSFER} /
 *       {@code VAT_TRANSFER_REVERSAL}（M149 月末结转，借 2221-02 贷 2221-01 贷 2221-06）
 *       <b>会把销项自己冲成 0</b>——真出了这张凭证却不排除，申报底稿第二天就变成「本期无销项」。</li>
 *   <li><b>退货行取负、{@code tax_rate IS NULL} 的行不过滤</b>（D3 / D6）：退货不过滤直接累加会把销项算高，
 *       而 NULL 税率行必须让 Java 侧计入「未拆税历史行」（取数层提前过滤会让那段代码变成死代码，坑 47）。</li>
 *   <li><b>{@code deleted = FALSE} 手写</b>：{@code @Select} 不会自动带逻辑删除；租户条件由租户拦截器拼。</li>
 * </ul>
 */
@Mapper
public interface VatFilingMapper {

    /** 凭证行按科目汇总的一组借贷（2221-01 / 2221-02） */
    @Data
    class SubjectSum {
        private String subjectCode;
        private BigDecimal debit;
        private BigDecimal credit;
    }

    /** 单据行按「方向 + 单据类型 + 税率」汇总的一组（附表原料） */
    @Data
    class DocRateSum {
        /** OUTPUT / INPUT */
        private String direction;
        /** SD / SR / PR / PT */
        private String docType;
        /** 行快照税率；历史行为 null */
        private BigDecimal taxRate;
        private Long lineCount;
        private BigDecimal netAmount;
        private BigDecimal taxAmount;
        private BigDecimal amount;
    }

    /**
     * 主表取数：期间内 POSTED 凭证中 2221-01 / 2221-02 的借贷发生额（账载口径，D1）。
     *
     * <p>排除 {@code PERIOD_CLOSING} 与 M149 的 {@code VAT_TRANSFER / VAT_TRANSFER_REVERSAL}
     * （见类注释第一条）。{@code in ('2221-01','2221-02')} 不写成 {@code like '2221%'}：
     * 父级 {@code 2221} 不记账，{@code 2221-06 未交增值税} 是结转的出口而不是「本期销项/进项」，
     * 混进主表会让应纳重复扣减。
     */
    @Select("SELECT l.subject_code AS subjectCode, "
            + "       COALESCE(SUM(l.debit_amount), 0) AS debit, "
            + "       COALESCE(SUM(l.credit_amount), 0) AS credit "
            + "FROM fin_voucher_line l JOIN fin_voucher v ON v.id = l.voucher_id "
            + "WHERE v.deleted = FALSE AND v.status = 'POSTED' "
            + "  AND COALESCE(v.biz_type, '') NOT IN ('PERIOD_CLOSING', 'VAT_TRANSFER', 'VAT_TRANSFER_REVERSAL') "
            + "  AND l.subject_code IN ('2221-01', '2221-02') "
            + "  AND v.voucher_date BETWEEN #{from} AND #{to} "
            + "GROUP BY l.subject_code")
    List<SubjectSum> selectVatLines(@Param("from") LocalDate from, @Param("to") LocalDate to);

    /**
     * 上期留抵（D4）：{@code before} 之前 2221 科目树的借方余额（借 − 贷）。
     *
     * <p>正数 = 可抵扣的留抵；负数 = 已计提未交的应交增值税。父级 {@code 2221} 本身不记账，
     * 但一并算进去不影响结果（它恒为 0）；排除清单与主表保持一致——月末结转是 2221 树内转移，
     * 排不排除数值都一样，但口径必须同源（两处各写一套，早晚会改歪一处）。
     */
    @Select("SELECT COALESCE(SUM(l.debit_amount - l.credit_amount), 0) "
            + "FROM fin_voucher_line l JOIN fin_voucher v ON v.id = l.voucher_id "
            + "WHERE v.deleted = FALSE AND v.status = 'POSTED' "
            + "  AND COALESCE(v.biz_type, '') NOT IN ('PERIOD_CLOSING', 'VAT_TRANSFER', 'VAT_TRANSFER_REVERSAL') "
            + "  AND l.subject_code LIKE '2221%' "
            + "  AND v.voucher_date < #{before}")
    BigDecimal selectOpeningVatBalance(@Param("before") LocalDate before);

    /**
     * 附表取数：期间内已审核的四类单据行，按「方向 + 单据类型 + 税率」汇总（退货取负）。
     *
     * <p>不在这里过滤 {@code tax_rate IS NULL}，也不在这里过滤税额为 0 的行（坑 47）——
     * Java 侧要把它们分到 {@code historyRows} 并计数。
     */
    @Select("SELECT 'OUTPUT' AS direction, 'SD' AS docType, i.tax_rate AS taxRate, COUNT(*) AS lineCount, "
            + "       COALESCE(SUM(i.net_amount), 0) AS netAmount, COALESCE(SUM(i.tax_amount), 0) AS taxAmount, "
            + "       COALESCE(SUM(i.amount), 0) AS amount "
            + "FROM sales_delivery_item i JOIN sales_delivery d ON d.id = i.delivery_id "
            + "WHERE d.deleted = FALSE AND d.status = 'APPROVED' "
            + "  AND d.delivery_date BETWEEN #{from} AND #{to} "
            + "GROUP BY i.tax_rate "
            + "UNION ALL "
            + "SELECT 'OUTPUT', 'SR', i.tax_rate, COUNT(*), "
            + "       COALESCE(SUM(-i.net_amount), 0), COALESCE(SUM(-i.tax_amount), 0), COALESCE(SUM(-i.amount), 0) "
            + "FROM sales_return_item i JOIN sales_return r ON r.id = i.return_id "
            + "WHERE r.deleted = FALSE AND r.status = 'APPROVED' "
            + "  AND r.return_date BETWEEN #{from} AND #{to} "
            + "GROUP BY i.tax_rate "
            + "UNION ALL "
            + "SELECT 'INPUT', 'PR', i.tax_rate, COUNT(*), "
            + "       COALESCE(SUM(i.net_amount), 0), COALESCE(SUM(i.tax_amount), 0), COALESCE(SUM(i.amount), 0) "
            + "FROM purchase_receive_item i JOIN purchase_receive r ON r.id = i.receive_id "
            + "WHERE r.deleted = FALSE AND r.status = 'APPROVED' "
            + "  AND r.receive_date BETWEEN #{from} AND #{to} "
            + "GROUP BY i.tax_rate "
            + "UNION ALL "
            + "SELECT 'INPUT', 'PT', i.tax_rate, COUNT(*), "
            + "       COALESCE(SUM(-i.net_amount), 0), COALESCE(SUM(-i.tax_amount), 0), COALESCE(SUM(-i.amount), 0) "
            + "FROM purchase_return_item i JOIN purchase_return r ON r.id = i.return_id "
            + "WHERE r.deleted = FALSE AND r.status = 'APPROVED' "
            + "  AND r.return_date BETWEEN #{from} AND #{to} "
            + "GROUP BY i.tax_rate")
    List<DocRateSum> selectDocRateRows(@Param("from") LocalDate from, @Param("to") LocalDate to);
}
