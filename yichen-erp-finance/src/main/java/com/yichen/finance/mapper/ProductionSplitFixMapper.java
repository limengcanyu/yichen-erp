package com.yichen.finance.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 生产成本口径订正的取数（M86，见 {@code docs/receipt-cost-split-design.md} D6）。
 *
 * <p>为什么不复用 {@code ProductionCostSummaryMapper.selectCostBalance}：那条是<b>报表口径</b>，
 * 只排除 {@code PERIOD_CLOSING}、<b>必须包含</b>订正凭证（报表的「实记」要反映订正结果）；
 * 订正自己算金额时则要<b>排除</b> {@code PROD_SPLIT_FIX}，否则「重算」会把上一次的订正额也算进余额，
 * 越算越偏。两个口径只差一个 biz_type，但语义相反，必须两条 SQL（AGENTS.md 坑 70 同族）。
 */
@Mapper
public interface ProductionSplitFixMapper {

    /**
     * 某成本科目截至 {@code toDate} 的借方净额（Σ借 − Σ贷），排除期末结转与生产口径订正。
     *
     * <p>负数 = 贷方余额。5001 出现贷方余额就是「完工工费从无借方」的症状（M86 §1.2）。
     */
    @Select("""
            SELECT COALESCE(SUM(l.debit_amount - l.credit_amount), 0)
            FROM fin_voucher_line l
            JOIN fin_voucher v ON v.id = l.voucher_id
            WHERE v.status = 'POSTED' AND v.deleted = FALSE
              AND l.subject_code = #{code}
              AND v.biz_type NOT IN ('PERIOD_CLOSING', 'PROD_SPLIT_FIX')
              AND v.voucher_date <= #{toDate}
            """)
    BigDecimal selectNetExcludingAdjust(@Param("code") String code, @Param("toDate") LocalDate toDate);

    /**
     * 期间内的领料金额（材料投入）。
     *
     * <p>与 {@code ProductionCostSummaryMapper.selectFlow} 同口径：{@code MES_OUT + MES_ISSUE}，
     * 退料（{@code MES_IN} 带 {@code source_biz_no}）不算领料。
     */
    @Select("""
            SELECT COALESCE(SUM(cost_amount), 0)
            FROM inv_transaction
            WHERE deleted = FALSE AND trans_type = 'MES_OUT' AND biz_type = 'MES_ISSUE'
              AND trans_time >= #{from} AND trans_time < #{to}
            """)
    BigDecimal selectIssueAmount(@Param("from") LocalDateTime from, @Param("to") LocalDateTime to);

    /** 期间内的完工入库总额（MES_IN + MES_WORK_ORDER + 无来源单号，即完工、不含退料） */
    @Select("""
            SELECT COALESCE(SUM(cost_amount), 0)
            FROM inv_transaction
            WHERE deleted = FALSE AND trans_type = 'MES_IN' AND biz_type = 'MES_WORK_ORDER'
              AND source_biz_no IS NULL
              AND trans_time >= #{from} AND trans_time < #{to}
            """)
    BigDecimal selectReceiptAmount(@Param("from") LocalDateTime from, @Param("to") LocalDateTime to);

    /**
     * 期间内<b>带有效材料分项</b>的完工金额（`splitAmountRatio` 的分子）。
     *
     * <p>判据与 {@code ProductionVoucherPoster#materialPart} 逐字同构：
     * 材料额 > 0 且不超过总额（超额的偏斜数据按「整额材料」不拆）。
     */
    @Select("""
            SELECT COALESCE(SUM(cost_amount), 0)
            FROM inv_transaction
            WHERE deleted = FALSE AND trans_type = 'MES_IN' AND biz_type = 'MES_WORK_ORDER'
              AND source_biz_no IS NULL
              AND trans_time >= #{from} AND trans_time < #{to}
              AND COALESCE(material_cost_amount, 0) > 0
              AND ABS(material_cost_amount) <= ABS(COALESCE(cost_amount, 0))
            """)
    BigDecimal selectReceiptSplitAmount(@Param("from") LocalDateTime from, @Param("to") LocalDateTime to);
}
