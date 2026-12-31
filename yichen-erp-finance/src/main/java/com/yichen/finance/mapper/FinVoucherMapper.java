package com.yichen.finance.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.finance.entity.FinVoucher;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface FinVoucherMapper extends BaseMapper<FinVoucher> {

    /**
     * 当日最大凭证号，<b>包含已逻辑删除的行</b>。
     * <p>反结转会把结转凭证逻辑删除，若按 BaseMapper 的常规查询取 max，号会回退到被删的那张，
     * 新凭证号与已删凭证重号（uk_fin_voucher_doc_no 是 WHERE deleted = FALSE 的部分索引，不会报错，
     * 但审计上会出现「同一个 PZ 号出现两次」）。见 AGENTS.md「逻辑删除会让当天单号最大值回退」。
     * <p>自定义 @Select 不会被 @TableLogic 追加 deleted 条件；tenant_id 由租户拦截器自动补。
     */
    @Select("SELECT doc_no FROM fin_voucher WHERE doc_no LIKE #{prefix} || '%' "
            + "ORDER BY doc_no DESC LIMIT 1")
    String selectMaxDocNoIncludeDeleted(@Param("prefix") String prefix);

    /**
     * 「有过凭证的年度」倒序列表。
     * <p>年度列表 = 近 3 年 ∪ 本集合 ∪ 已年结年度，与 FinPeriodService.list() 的并集策略同构。
     * <p>自定义 @Select 不手写 tenant_id——租户拦截器会自动补，手写一遍会变成两个条件。
     */
    @Select("SELECT DISTINCT EXTRACT(YEAR FROM voucher_date)::int AS year FROM fin_voucher "
            + "WHERE deleted = FALSE AND voucher_date IS NOT NULL")
    List<Integer> selectVoucherYears();

    /**
     * 某年度是否已有年结凭证（biz_type 字面量与 FinanceService.BIZ_TYPE_YEAR_CLOSING 一致）。
     * <p>做成 mapper 方法而不是调 YearClosingService：FinPeriodService / ProfitTransferService 都要用它做
     * 逆向守卫，反过来注入 YearClosingService 就是构造环（AGENTS.md 坑 29）。
     * <p>deleted 条件必须手写——自定义 @Select 不会被 @TableLogic 追加；tenant_id 由拦截器自动补。
     */
    @Select("SELECT COUNT(1) FROM fin_voucher "
            + "WHERE biz_type = 'YEAR_CLOSING' AND biz_id = #{year} AND deleted = FALSE")
    int countYearClosing(@Param("year") long year);

    /**
     * 某科目在指定期间的本期余额（借方为正，只算 POSTED）。
     * <p>M59-B 用它回答「5101 制造费用上到底挂了多少」（归集单视图的 glBalance / glDiff）。
     */
    @org.apache.ibatis.annotations.Select("SELECT COALESCE(SUM(COALESCE(l.debit_amount, 0) - COALESCE(l.credit_amount, 0)), 0) "
            + "FROM fin_voucher_line l JOIN fin_voucher v ON v.id = l.voucher_id "
            + "WHERE v.status = 'POSTED' AND v.deleted = FALSE AND l.deleted = FALSE "
            + "AND l.subject_code = #{code} AND to_char(v.voucher_date, 'YYYY-MM') = #{period}")
    java.math.BigDecimal selectPeriodDebitBalance(@org.apache.ibatis.annotations.Param("code") String code,
                                                  @org.apache.ibatis.annotations.Param("period") String period);

    /**
     * 某科目「截至某日」的累计余额（借方为正，只算 POSTED）。
     * <p>M87 生产成本差异期末结转要用它拿 5002 的 **累计** 余额：差异是历史累积的，
     * {@link #selectPeriodDebitBalance} 的本期发生额口径会把往期残额漏掉（设计 D17）。
     */
    @org.apache.ibatis.annotations.Select("SELECT COALESCE(SUM(COALESCE(l.debit_amount, 0) - COALESCE(l.credit_amount, 0)), 0) "
            + "FROM fin_voucher_line l JOIN fin_voucher v ON v.id = l.voucher_id "
            + "WHERE v.status = 'POSTED' AND v.deleted = FALSE AND l.deleted = FALSE "
            + "AND l.subject_code = #{code} AND v.voucher_date <= #{toDate}")
    java.math.BigDecimal selectDebitBalanceUntil(@org.apache.ibatis.annotations.Param("code") String code,
                                                 @org.apache.ibatis.annotations.Param("toDate") java.time.LocalDate toDate);

    /**
     * 某科目在某个 {@code biz_type} 上的「截至某日累计」借/贷发生额（M127 差异结转口径闸门）。
     *
     * <p>口径必须与 {@link #selectDebitBalanceUntil} 一致（含 {@code l.deleted = FALSE}），
     * 否则「几段之和 == 余额」的恒等式会被一条被逻辑删除的分录打破。
     */
    @org.apache.ibatis.annotations.Select("SELECT COALESCE(SUM(COALESCE(l.debit_amount, 0)), 0) AS debit, "
            + "COALESCE(SUM(COALESCE(l.credit_amount, 0)), 0) AS credit "
            + "FROM fin_voucher_line l JOIN fin_voucher v ON v.id = l.voucher_id "
            + "WHERE v.status = 'POSTED' AND v.deleted = FALSE AND l.deleted = FALSE "
            + "AND l.subject_code = #{code} AND v.biz_type = #{bizType} AND v.voucher_date <= #{toDate}")
    AmountRow selectSubjectAmountUntil(@org.apache.ibatis.annotations.Param("code") String code,
                                       @org.apache.ibatis.annotations.Param("bizType") String bizType,
                                       @org.apache.ibatis.annotations.Param("toDate") java.time.LocalDate toDate);

    /**
     * M129：同一科目、同一业务类型，按凭证单号（{@code v.biz_no}）汇总净额（贷 − 借）。
     *
     * <p>口径与 {@link #selectSubjectAmountUntil} 完全一致（{@code POSTED} + 双 deleted 判定），
     * 这样「逐单净额之和 == 总额」恒成立；少了这条，M129 的 `identity` 残差会带着噪声。
     */
    @org.apache.ibatis.annotations.Select("SELECT "
            + "CASE WHEN v.biz_no LIKE '%-FIX' THEN LEFT(v.biz_no, LENGTH(v.biz_no) - 4) ELSE v.biz_no END AS bizNo, "
            + "COALESCE(SUM(COALESCE(l.credit_amount, 0)), 0) - COALESCE(SUM(COALESCE(l.debit_amount, 0)), 0) AS net "
            + "FROM fin_voucher_line l JOIN fin_voucher v ON v.id = l.voucher_id "
            + "WHERE v.status = 'POSTED' AND v.deleted = FALSE AND l.deleted = FALSE "
            + "AND l.subject_code = #{code} AND v.biz_type = #{bizType} AND v.voucher_date <= #{toDate} "
            + "AND v.biz_no IS NOT NULL "
            // M129 的订正凭证 biz_no 带 -FIX：它的钱要算回原单头上，否则补完订正后
            // 原单仍被算成「对方科目记错」，补账端点变成永远补不平的按钮
            + "GROUP BY CASE WHEN v.biz_no LIKE '%-FIX' THEN LEFT(v.biz_no, LENGTH(v.biz_no) - 4) "
            + "ELSE v.biz_no END")
    java.util.List<BizNoNetRow> selectSubjectNetByBizNo(@org.apache.ibatis.annotations.Param("code") String code,
                                                        @org.apache.ibatis.annotations.Param("bizType") String bizType,
                                                        @org.apache.ibatis.annotations.Param("toDate") java.time.LocalDate toDate);

    /**
     * M129：某业务类型下「已有凭证」的单号（不限科目）。
     *
     * <p>用来区分「一张都没有」与「有但记到别的科目」——真机 {@code CA20261218-006} 的凭证只有
     * {@code 借 5001}、没有 5002 行，只看 5002 净额会把它误判成「缺凭证」。
     * 排除 {@code -FIX} 后缀的订正凭证，否则补齐后再跑会把订正过的单判成「已有凭证」而错过原单。
     */
    @org.apache.ibatis.annotations.Select("SELECT DISTINCT v.biz_no FROM fin_voucher v "
            + "WHERE v.status = 'POSTED' AND v.deleted = FALSE AND v.biz_type = #{bizType} "
            + "AND v.voucher_date <= #{toDate} AND v.biz_no IS NOT NULL "
            + "AND v.biz_no NOT LIKE '%-FIX'")
    java.util.List<String> selectBizNosWithVoucher(@org.apache.ibatis.annotations.Param("bizType") String bizType,
                                                   @org.apache.ibatis.annotations.Param("toDate") java.time.LocalDate toDate);

    /** {@link #selectSubjectNetByBizNo} 的行对象（普通 POJO，理由见 {@link AmountRow}） */
    class BizNoNetRow {
        private String bizNo;
        private java.math.BigDecimal net;

        public String getBizNo() {
            return bizNo;
        }

        public void setBizNo(String bizNo) {
            this.bizNo = bizNo;
        }

        public java.math.BigDecimal getNet() {
            return net;
        }

        public void setNet(java.math.BigDecimal net) {
            this.net = net;
        }
    }

    /**
     * 借/贷两列的行对象。
     *
     * <p>不用 record 直接接：MyBatis 的构造参数映射要求列顺序与全参构造严格对齐，
     * 而 {@code MapUnderscoreToCamelCase} 对构造映射不生效，容易在「换个列别名」时静默串列。
     * 普通 POJO + setter 最稳（与 {@code report} 模块的同类行对象一致）。
     */
    class AmountRow {
        private java.math.BigDecimal debit;
        private java.math.BigDecimal credit;

        public java.math.BigDecimal getDebit() {
            return debit;
        }

        public void setDebit(java.math.BigDecimal debit) {
            this.debit = debit;
        }

        public java.math.BigDecimal getCredit() {
            return credit;
        }

        public void setCredit(java.math.BigDecimal credit) {
            this.credit = credit;
        }
    }

    // ---------------------------------------------------------------- M105 材料成本差异分摊的三个取数

    /** 一组科目「截至某日」的累计净额（借 − 贷，只算 POSTED）。M105 用它取期初存货净额。 */
    @Select("<script>SELECT COALESCE(SUM(COALESCE(l.debit_amount, 0) - COALESCE(l.credit_amount, 0)), 0) "
            + "FROM fin_voucher_line l JOIN fin_voucher v ON v.id = l.voucher_id "
            + "WHERE v.status = 'POSTED' AND v.deleted = FALSE AND l.deleted = FALSE "
            + "AND v.voucher_date &lt;= #{toDate} AND l.subject_code IN "
            + "<foreach collection='codes' item='c' open='(' separator=',' close=')'>#{c}</foreach></script>")
    java.math.BigDecimal selectNetUntil(@org.apache.ibatis.annotations.Param("codes") java.util.List<String> codes,
                                        @org.apache.ibatis.annotations.Param("toDate") java.time.LocalDate toDate);

    /** 一组科目在 {@code [from, to]} 区间的借方发生额合计（只算 POSTED）。M105 用它取本期入库。 */
    @Select("<script>SELECT COALESCE(SUM(COALESCE(l.debit_amount, 0)), 0) "
            + "FROM fin_voucher_line l JOIN fin_voucher v ON v.id = l.voucher_id "
            + "WHERE v.status = 'POSTED' AND v.deleted = FALSE AND l.deleted = FALSE "
            + "AND v.voucher_date &gt;= #{from} AND v.voucher_date &lt;= #{to} AND l.subject_code IN "
            + "<foreach collection='codes' item='c' open='(' separator=',' close=')'>#{c}</foreach></script>")
    java.math.BigDecimal selectDebitBetween(@org.apache.ibatis.annotations.Param("codes") java.util.List<String> codes,
                                            @org.apache.ibatis.annotations.Param("from") java.time.LocalDate from,
                                            @org.apache.ibatis.annotations.Param("to") java.time.LocalDate to);

    /** 一组科目在 {@code [from, to]} 区间的贷方发生额合计（只算 POSTED）。M105 用它取本期出库。 */
    @Select("<script>SELECT COALESCE(SUM(COALESCE(l.credit_amount, 0)), 0) "
            + "FROM fin_voucher_line l JOIN fin_voucher v ON v.id = l.voucher_id "
            + "WHERE v.status = 'POSTED' AND v.deleted = FALSE AND l.deleted = FALSE "
            + "AND v.voucher_date &gt;= #{from} AND v.voucher_date &lt;= #{to} AND l.subject_code IN "
            + "<foreach collection='codes' item='c' open='(' separator=',' close=')'>#{c}</foreach></script>")
    java.math.BigDecimal selectCreditBetween(@org.apache.ibatis.annotations.Param("codes") java.util.List<String> codes,
                                             @org.apache.ibatis.annotations.Param("from") java.time.LocalDate from,
                                             @org.apache.ibatis.annotations.Param("to") java.time.LocalDate to);
}
