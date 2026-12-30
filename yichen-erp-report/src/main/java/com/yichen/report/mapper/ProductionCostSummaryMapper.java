package com.yichen.report.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 生产成本月结取数（M76）。全部只读，三条 {@code @Select} + 两条期间归属查询。
 *
 * <p>注意：注解里的 SQL 不能出现 XML 实体（{@code &gt;} / {@code &lt;}，坑 128），比较符号一律裸写。
 */
@Mapper
public interface ProductionCostSummaryMapper {

    /** 流水汇总行：kind = material / material_return / receipt */
    class FlowRow {
        private String kind;
        private long txCount;
        private BigDecimal qty;
        private BigDecimal amount;
        private long unsplitCount;
        /** 完工行的「材料部分」合计（M86）：无分项/偏斜数据按整额算材料，与 poster 的记账规则同构 */
        private BigDecimal materialAmount;
        /** 完工行里「带有效材料分项」的那部分金额（M86）：{@code splitAmountRatio} 的分子 */
        private BigDecimal splitAmount;

        public String getKind() {
            return kind;
        }

        public void setKind(String kind) {
            this.kind = kind;
        }

        public BigDecimal getMaterialAmount() {
            return materialAmount;
        }

        public void setMaterialAmount(BigDecimal materialAmount) {
            this.materialAmount = materialAmount;
        }

        public BigDecimal getSplitAmount() {
            return splitAmount;
        }

        public void setSplitAmount(BigDecimal splitAmount) {
            this.splitAmount = splitAmount;
        }

        public long getTxCount() {
            return txCount;
        }

        public void setTxCount(long txCount) {
            this.txCount = txCount;
        }

        public BigDecimal getQty() {
            return qty;
        }

        public void setQty(BigDecimal qty) {
            this.qty = qty;
        }

        public BigDecimal getAmount() {
            return amount;
        }

        public void setAmount(BigDecimal amount) {
            this.amount = amount;
        }

        public long getUnsplitCount() {
            return unsplitCount;
        }

        public void setUnsplitCount(long unsplitCount) {
            this.unsplitCount = unsplitCount;
        }
    }

    /** 简单合计行：笔数 + 金额（+ 排除数） */
    class SumRow {
        private long cnt;
        private BigDecimal amount;
        private long excludedCount;

        public long getCnt() {
            return cnt;
        }

        public void setCnt(long cnt) {
            this.cnt = cnt;
        }

        public BigDecimal getAmount() {
            return amount;
        }

        public void setAmount(BigDecimal amount) {
            this.amount = amount;
        }

        public long getExcludedCount() {
            return excludedCount;
        }

        public void setExcludedCount(long excludedCount) {
            this.excludedCount = excludedCount;
        }
    }

    /**
     * 期间内的领料 / 完工 / 退料。
     *
     * <p>完工与退料的区分靠 {@code source_biz_no}（M59-A D3）：MES 退料带原领料单号，
     * 完工入库为空。混在一起算会把退料当成完工。
     */
    @Select("""
            SELECT CASE WHEN trans_type = 'MES_OUT' THEN 'material'
                        WHEN source_biz_no IS NULL   THEN 'receipt'
                        ELSE 'material_return' END                         AS kind,
                   COUNT(*)                                                AS tx_count,
                   COALESCE(SUM(quantity), 0)                              AS qty,
                   COALESCE(SUM(cost_amount), 0)                           AS amount,
                   COUNT(*) FILTER (WHERE material_cost_amount IS NULL
                                      AND labor_cost_amount IS NULL
                                      AND overhead_cost_amount IS NULL)    AS unsplit_count,
                   COALESCE(SUM(CASE WHEN trans_type = 'MES_IN' AND source_biz_no IS NULL
                                     THEN CASE WHEN COALESCE(material_cost_amount, 0) > 0
                                                AND ABS(material_cost_amount) <= ABS(COALESCE(cost_amount, 0))
                                               THEN SIGN(COALESCE(cost_amount, 0)) * ABS(material_cost_amount)
                                               ELSE COALESCE(cost_amount, 0) END
                                     ELSE 0 END), 0)                       AS material_amount,
                   COALESCE(SUM(CASE WHEN trans_type = 'MES_IN' AND source_biz_no IS NULL
                                      AND COALESCE(material_cost_amount, 0) > 0
                                      AND ABS(material_cost_amount) <= ABS(COALESCE(cost_amount, 0))
                                     THEN cost_amount ELSE 0 END), 0)      AS split_amount
            FROM inv_transaction
            WHERE deleted = FALSE
              AND trans_time >= #{from} AND trans_time < #{to}
              AND ((trans_type = 'MES_OUT' AND biz_type = 'MES_ISSUE')
                OR (trans_type = 'MES_IN'  AND biz_type = 'MES_WORK_ORDER'))
            GROUP BY kind
            """)
    List<FlowRow> selectFlow(@Param("from") LocalDateTime from, @Param("to") LocalDateTime to);

    /** 累计流动（不设起点，只截止到 {@code to}） */
    @Select("""
            SELECT CASE WHEN trans_type = 'MES_OUT' THEN 'material'
                        WHEN source_biz_no IS NULL   THEN 'receipt'
                        ELSE 'material_return' END                         AS kind,
                   COUNT(*)                                                AS tx_count,
                   COALESCE(SUM(quantity), 0)                              AS qty,
                   COALESCE(SUM(cost_amount), 0)                           AS amount,
                   COUNT(*) FILTER (WHERE material_cost_amount IS NULL
                                      AND labor_cost_amount IS NULL
                                      AND overhead_cost_amount IS NULL)    AS unsplit_count,
                   COALESCE(SUM(CASE WHEN trans_type = 'MES_IN' AND source_biz_no IS NULL
                                     THEN CASE WHEN COALESCE(material_cost_amount, 0) > 0
                                                AND ABS(material_cost_amount) <= ABS(COALESCE(cost_amount, 0))
                                               THEN SIGN(COALESCE(cost_amount, 0)) * ABS(material_cost_amount)
                                               ELSE COALESCE(cost_amount, 0) END
                                     ELSE 0 END), 0)                       AS material_amount,
                   COALESCE(SUM(CASE WHEN trans_type = 'MES_IN' AND source_biz_no IS NULL
                                      AND COALESCE(material_cost_amount, 0) > 0
                                      AND ABS(material_cost_amount) <= ABS(COALESCE(cost_amount, 0))
                                     THEN cost_amount ELSE 0 END), 0)      AS split_amount
            FROM inv_transaction
            WHERE deleted = FALSE
              AND trans_time < #{to}
              AND ((trans_type = 'MES_OUT' AND biz_type = 'MES_ISSUE')
                OR (trans_type = 'MES_IN'  AND biz_type = 'MES_WORK_ORDER'))
            GROUP BY kind
            """)
    List<FlowRow> selectFlowBefore(@Param("to") LocalDateTime to);

    /**
     * 完工成本重估差额（期间内）：只算**挂在完工入库流水上的** {@code COST_ADJ} 与 {@code COST_REALIZED}。
     *
     * <p>这一条是 5002 口径的关键（M76-a 修正）：重估差额有两类，
     * <ul>
     *   <li>挂在 {@code MES_IN} 完工流水上的（{@code inv_cost_adjust} 按工单重估、{@code M59-B} 分配后重估）
     *       —— 凭证是「借 1405（在库部分）/ 借 6401（已实现部分）/ 贷 5002」，属于 5002 的贷方，必须扣；</li>
     *   <li>挂在别的流水上的（M22-B 存货单价重估）—— 只动存货计价，不碰 5002。</li>
     * </ul>
     * 两类混起来算，5002 的应记额会凭空多出领料重估那一截（真机差 902.14）。
     *
     * <p><b>M89 起类型有两个</b>：{@code COST_ADJ}（还有在手）与 {@code COST_REALIZED}（批次已发完，
     * 凭证只有「借 6401 / 贷 5002」）。两者对 5002 都是贷方，必须一起算——只认 {@code COST_ADJ}
     * 会让「已发完批次的重估」从 5002 应记额里消失。
     */
    @Select("""
            SELECT COUNT(*)                              AS cnt,
                   COALESCE(SUM(a.cost_amount), 0)       AS amount,
                   0                                     AS excluded_count
            FROM inv_transaction a
            WHERE a.deleted = FALSE AND a.trans_type IN ('COST_ADJ', 'COST_REALIZED')
              AND a.trans_time >= #{from} AND a.trans_time < #{to}
              AND a.biz_id IN (SELECT i.id FROM inv_transaction i
                               WHERE i.deleted = FALSE AND i.trans_type = 'MES_IN'
                                 AND i.biz_type = 'MES_WORK_ORDER')
            """)
    SumRow selectReceiptRevaluation(@Param("from") LocalDateTime from, @Param("to") LocalDateTime to);

    /** 完工成本重估差额（累计，两类同 {@link #selectReceiptRevaluation}） */
    @Select("""
            SELECT COUNT(*)                              AS cnt,
                   COALESCE(SUM(a.cost_amount), 0)       AS amount,
                   0                                     AS excluded_count
            FROM inv_transaction a
            WHERE a.deleted = FALSE AND a.trans_type IN ('COST_ADJ', 'COST_REALIZED')
              AND a.trans_time < #{to}
              AND a.biz_id IN (SELECT i.id FROM inv_transaction i
                               WHERE i.deleted = FALSE AND i.trans_type = 'MES_IN'
                                 AND i.biz_type = 'MES_WORK_ORDER')
            """)
    SumRow selectReceiptRevaluationBefore(@Param("to") LocalDateTime to);

    /**
     * 成本类科目的实记余额（借 − 贷），**排除期末结转凭证**。
     *
     * <p>为什么不用 {@code FinanceService.subjectBalance}：它算的是「科目总余额」，会把
     * {@code PERIOD_CLOSING} 的分录算进来。M51 之前结转损益的范围写的是
     * {@code category IN ('INCOME','EXPENSE')}，5 开头的成本类也被结转过（真机 5001 被搬走
     * 2,330.16），于是「成本科目余额」里混进了「已经结到本年利润」的部分 —— 用它当在制，
     * 数字是假的。成本科目本来就没有期末结转，这里按坑 67 的同款处理自己查凭证行。
     */
    @Select("""
            SELECT COALESCE(SUM(l.debit_amount - l.credit_amount), 0)
            FROM fin_voucher_line l
            JOIN fin_voucher v ON v.id = l.voucher_id
            WHERE v.status = 'POSTED' AND v.deleted = FALSE
              AND l.subject_code = #{code}
              AND v.biz_type <> 'PERIOD_CLOSING'
              AND v.voucher_date <= #{toDate}
            """)
    BigDecimal selectCostBalance(@Param("code") String code, @Param("toDate") LocalDate toDate);

    /** 凭证侧借/贷发生额（DTO：借、贷两列） */
    class DebitCreditRow {
        private BigDecimal debit;
        private BigDecimal credit;

        public BigDecimal getDebit() {
            return debit;
        }

        public void setDebit(BigDecimal debit) {
            this.debit = debit;
        }

        public BigDecimal getCredit() {
            return credit;
        }

        public void setCredit(BigDecimal credit) {
            this.credit = credit;
        }
    }

    /** 某成本科目在凭证侧的借/贷发生额（同样排除期末结转） */
    @Select("""
            SELECT COALESCE(SUM(l.debit_amount), 0)  AS debit,
                   COALESCE(SUM(l.credit_amount), 0) AS credit
            FROM fin_voucher_line l
            JOIN fin_voucher v ON v.id = l.voucher_id
            WHERE v.status = 'POSTED' AND v.deleted = FALSE
              AND l.subject_code = #{code}
              AND v.biz_type <> 'PERIOD_CLOSING'
              AND v.voucher_date <= #{toDate}
            """)
    DebitCreditRow selectDebitCredit(@Param("code") String code, @Param("toDate") LocalDate toDate);

    /**
     * 某成本科目「已订正净额」= Σ(借 − 贷)，只取 {@code PROD_SPLIT_FIX} 凭证（M86 D8）。
     *
     * <p>为什么要单独读出来：订正只动凭证侧、不动流水侧，所以「应记」不会跟着变。
     * 若 {@code diff = actual − should} 直接算，订正后 5001 会突然多出 1,081.56 的差额而报红——
     * 把「修账」变成「报错」。{@code diff = actual − should − adjustAmount} 让订正前后逐分不变，
     * 同时用一列把这笔钱是怎么消失的写清楚。
     *
     * <p>符号与 {@code actual} 同口径（借 − 贷）：5001 行是正数（订正借记它），5002 行是负数。
     * <b>不能取绝对值</b>，否则两个科目各差 1,081.56。
     */
    @Select("""
            SELECT COALESCE(SUM(l.debit_amount - l.credit_amount), 0)
            FROM fin_voucher_line l
            JOIN fin_voucher v ON v.id = l.voucher_id
            WHERE v.status = 'POSTED' AND v.deleted = FALSE
              AND l.subject_code = #{code}
              AND v.biz_type = 'PROD_SPLIT_FIX'
              AND v.voucher_date <= #{toDate}
            """)
    BigDecimal selectAdjustAmount(@Param("code") String code, @Param("toDate") LocalDate toDate);

    /**
     * 生产成本差异的「已结转净额」= Σ(−balance_amount)，只取 APPLIED 的结转单（M87 D17）。
     *
     * <p>符号定义与 {@code actual} 同口径（借 − 贷）：结转把 5002 的贷方余额 1,081.5533 摊掉，
     * 相当于「使该科目净额 +1,081.5533」，所以取负号。只有 5002 有值——表里只记 5002 的结转，
     * 其它成本科目调用方按 0 处理。
     *
     * <p>按 {@code period <= toPeriod} 取累计：结转单是「某期末把当时余额摊平」，
     * 后一期的结转不能算进前一期的对账（与 {@code selectAdjustAmount} 的 {@code voucher_date <=} 同理）。
     */
    @Select("""
            SELECT COALESCE(SUM(-c.balance_amount), 0)
            FROM inv_cost_variance_close c
            WHERE c.deleted = FALSE AND c.status = 'APPLIED'
              AND c.period <= #{toPeriod}
            """)
    BigDecimal selectClosedAmount(@Param("toPeriod") String toPeriod);

    /** 科目名（取不到由调用方用兜底名） */
    @Select("SELECT subject_name FROM fin_voucher_line WHERE subject_code = #{code} ORDER BY id DESC LIMIT 1")
    String selectSubjectName(@Param("code") String code);

    /** 工费归集（during 期末为止，{@code toPeriod} 形如 2026-12，字典序可比） */
    @Select("""
            SELECT COUNT(i.id)                           AS cnt,
                   COALESCE(SUM(i.amount), 0)            AS amount,
                   0                                     AS excluded_count
            FROM inv_overhead_period p
            LEFT JOIN inv_overhead_item i ON i.period_id = p.id AND i.deleted = FALSE
            WHERE p.deleted = FALSE AND p.status = 'POSTED'
              AND p.period >= #{fromPeriod} AND p.period <= #{toPeriod}
            """)
    SumRow selectCollected(@Param("fromPeriod") String fromPeriod, @Param("toPeriod") String toPeriod);

    /** 制造费用分配（期间段内，按 {@code period} 字符串比较） */
    @Select("""
            SELECT COUNT(*)                                   AS cnt,
                   COALESCE(SUM(total_amount), 0)             AS amount,
                   COALESCE(SUM(excluded_count), 0)           AS excluded_count
            FROM inv_overhead_allocation
            WHERE deleted = FALSE AND status = 'APPLIED'
              AND period >= #{fromPeriod} AND period <= #{toPeriod}
            """)
    SumRow selectAllocated(@Param("fromPeriod") String fromPeriod, @Param("toPeriod") String toPeriod);

    // ------------------------------------------------------------ M126：在制差异分层

    /**
     * 完工流水里「本该拆到 5002」的工费段合计（M126）。
     *
     * <p>拆行规则与 {@code ProductionVoucherPoster#materialPart} 同构：材料额取
     * {@code min(materialCost, |cost|)}（材料额缺失或 ≤0 时整额算材料、工费段为 0），工费段 = {@code |cost| − 材料段}。
     * 真机 2026-12：57 笔无分项 → 工费段 0；11 笔有分项 {@code 1028.372 − 206.6592 = 821.7128}；
     * 3 笔材料额大于总额（偏斜）被截到总额 → 0。
     */
    @Select("""
            SELECT COALESCE(SUM(
                       ABS(COALESCE(cost_amount, 0))
                       - CASE WHEN COALESCE(material_cost_amount, 0) > 0
                              THEN LEAST(COALESCE(material_cost_amount, 0), ABS(COALESCE(cost_amount, 0)))
                              ELSE ABS(COALESCE(cost_amount, 0)) END
                   ), 0)
            FROM inv_transaction
            WHERE deleted = FALSE AND trans_type = 'MES_IN' AND biz_type = 'MES_WORK_ORDER'
              AND source_biz_no IS NULL
              AND trans_time < #{to}
            """)
    BigDecimal selectReceiptFeeSegment(@Param("to") LocalDateTime to);

    /** 完工凭证已经拆到 5002 的部分（{@code PROD_RECEIPT} 贷 5002），与 {@link #selectReceiptFeeSegment} 相减即镜像差 */
    @Select("""
            SELECT COALESCE(SUM(l.credit_amount - l.debit_amount), 0)
            FROM fin_voucher_line l
            JOIN fin_voucher v ON v.id = l.voucher_id
            WHERE v.status = 'POSTED' AND v.deleted = FALSE
              AND l.subject_code = '5002'
              AND v.biz_type = 'PROD_RECEIPT'
              AND v.voucher_date <= #{toDate}
            """)
    BigDecimal selectReceiptVarianceCredited(@Param("toDate") LocalDate toDate);

    /** {@code COST_ADJUST} 凭证在某个科目上的借/贷发生额（M126：5002 净额、5001 旧口径） */
    @Select("""
            SELECT COALESCE(SUM(l.debit_amount), 0)  AS debit,
                   COALESCE(SUM(l.credit_amount), 0) AS credit
            FROM fin_voucher_line l
            JOIN fin_voucher v ON v.id = l.voucher_id
            WHERE v.status = 'POSTED' AND v.deleted = FALSE
              AND l.subject_code = #{code}
              AND v.biz_type = 'COST_ADJUST'
              AND v.voucher_date <= #{toDate}
            """)
    DebitCreditRow selectCostAdjustDebitCredit(@Param("code") String code, @Param("toDate") LocalDate toDate);

    /** 重估未配对明细行（M126）：流水侧与凭证侧共用 */
    class RevalRow {
        private String bizNo;
        private BigDecimal amount;
        private LocalDateTime moment;

        public String getBizNo() {
            return bizNo;
        }

        public void setBizNo(String bizNo) {
            this.bizNo = bizNo;
        }

        public BigDecimal getAmount() {
            return amount;
        }

        public void setAmount(BigDecimal amount) {
            this.amount = amount;
        }

        public LocalDateTime getMoment() {
            return moment;
        }

        public void setMoment(LocalDateTime moment) {
            this.moment = moment;
        }
    }

    /**
     * 重估流水清单（M126）：只取挂在完工流水上的两类，一笔一行，用于与凭证做金额配平。
     *
     * <p>口径与 {@link #selectReceiptRevaluationBefore} 完全一致——配平的两侧必须同源，
     * 否则「总量差」和「未配对清单」会自相矛盾。
     */
    @Select("""
            SELECT a.biz_no                  AS bizNo,
                   COALESCE(a.cost_amount, 0) AS amount,
                   a.trans_time               AS moment
            FROM inv_transaction a
            WHERE a.deleted = FALSE AND a.trans_type IN ('COST_ADJ', 'COST_REALIZED')
              AND a.trans_time < #{to}
              AND a.biz_id IN (SELECT i.id FROM inv_transaction i
                               WHERE i.deleted = FALSE AND i.trans_type = 'MES_IN'
                                 AND i.biz_type = 'MES_WORK_ORDER')
            ORDER BY a.trans_time, a.biz_no
            """)
    List<RevalRow> selectRevalFlowRows(@Param("to") LocalDateTime to);

    /** 重估凭证清单（M126）：一张凭证一行，金额 = 5002 的「贷 − 借」 */
    @Select("""
            SELECT v.biz_no                                  AS bizNo,
                   COALESCE(SUM(l.credit_amount - l.debit_amount), 0) AS amount,
                   MIN(v.created_time)                       AS moment
            FROM fin_voucher v
            JOIN fin_voucher_line l ON l.voucher_id = v.id
            WHERE v.status = 'POSTED' AND v.deleted = FALSE AND l.deleted = FALSE
              AND l.subject_code = '5002'
              AND v.biz_type = 'COST_ADJUST'
              AND v.voucher_date <= #{toDate}
            GROUP BY v.biz_no
            ORDER BY MIN(v.created_time), v.biz_no
            """)
    List<RevalRow> selectRevalVoucherRows(@Param("toDate") LocalDate toDate);
}
