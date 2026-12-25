package com.yichen.finance.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.finance.dto.BankVoucherLineView;
import com.yichen.finance.entity.FinBankStatementLine;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 银行流水行与对账取数（M81）。
 *
 * <p><b>三条纪律</b>（改之前先看 {@code docs/bank-reconciliation-design.md} §5）：</p>
 * <ul>
 *   <li><b>「未被匹配」一律用 {@code NOT EXISTS}，不用 {@code NOT IN}</b>：子查询里一旦出现 NULL，
 *       {@code NOT IN} 会让整条 SQL 返回空集（坑 83 同源）。</li>
 *   <li><b>金额比较走「差 < 0.01」</b>而不是 {@code =}：界面按两位小数显示，
 *       四位小数的厘级尾差会让本该匹配的行永远匹配不上（坑 42）。</li>
 *   <li><b>{@code <} {@code <=} {@code <>} 一律写实体</b>：注解里的裸 {@code <} 会让 XML 解析失败，
 *       报错长相离真正的错五行远（坑 56/81/129）。</li>
 * </ul>
 *
 * <p>{@code deleted = FALSE} 必须手写（{@code @Select} 不自动带逻辑删除）；
 * 租户条件由租户拦截器拼接，不要手写。</p>
 */
@Mapper
public interface FinBankStatementLineMapper extends BaseMapper<FinBankStatementLine> {

    /**
     * 按分录 id 取一行（手工匹配置信校验用）：只回 POSTED 凭证的行。
     * <p>不做「先查候选再筛」——候选查询带金额与日期条件，校验一个明确 id 时会查不到。
     */
    @Select("""
            SELECT v.id AS voucher_id, v.doc_no AS voucher_no, v.voucher_date AS voucher_date,
                   v.biz_type AS biz_type, v.biz_no AS biz_no,
                   l.id AS line_id, l.line_no AS line_no, l.summary AS summary,
                   l.subject_code AS subject_code,
                   COALESCE(l.debit_amount, 0) AS debit_amount,
                   COALESCE(l.credit_amount, 0) AS credit_amount
            FROM fin_voucher_line l
            JOIN fin_voucher v ON v.id = l.voucher_id AND v.deleted = FALSE
            WHERE l.deleted = FALSE
              AND v.status = 'POSTED'
              AND l.id = #{lineId}
            """)
    List<BankVoucherLineView> selectVoucherLineById(@Param("lineId") Long lineId);

    /** 对账单内下一个行号：<b>含已逻辑删除的行</b>，否则删掉最后一行后重建会撞 uk_fin_bank_line_seq */
    @Select("SELECT COALESCE(MAX(seq), 0) FROM fin_bank_statement_line WHERE statement_id = #{statementId}")
    int selectMaxSeq(@Param("statementId") Long statementId);

    /**
     * 企业侧现金分录候选（自动匹配 / 手工匹配候选 / 调节表「企业已记银行未记」共用一条 SQL）。
     *
     * @param accountCode 银行存款科目编码，按前缀含下级
     * @param from        凭证日期下界
     * @param to          凭证日期上界
     * @param targetDate  目标交易日期（只用于排序：谁的日期最接近）
     * @param direction   IN 收入（分录在借方）/ OUT 支出（分录在贷方）
     * @param amount      流水金额（正数）
     * @param limit       上限（自动匹配取 20 条足够判定 ambiguous，手工候选取 100）
     */
    @Select("""
            <script>
            SELECT v.id AS voucher_id, v.doc_no AS voucher_no, v.voucher_date AS voucher_date,
                   v.biz_type AS biz_type, v.biz_no AS biz_no,
                   l.id AS line_id, l.line_no AS line_no, l.summary AS summary,
                   l.subject_code AS subject_code,
                   COALESCE(l.debit_amount, 0) AS debit_amount,
                   COALESCE(l.credit_amount, 0) AS credit_amount
            FROM fin_voucher_line l
            JOIN fin_voucher v ON v.id = l.voucher_id AND v.deleted = FALSE
            WHERE l.deleted = FALSE
              AND v.status = 'POSTED'
              AND (l.subject_code = #{accountCode} OR l.subject_code LIKE CONCAT(#{accountCode}, '%'))
              AND v.voucher_date >= #{from}
              AND v.voucher_date &lt;= #{to}
              AND NOT EXISTS (SELECT 1 FROM fin_bank_statement_line bl
                              WHERE bl.matched_line_id = l.id AND bl.deleted = FALSE)
              <choose>
                <when test="direction == 'IN'">
                  AND ABS(COALESCE(l.debit_amount, 0) - #{amount}) &lt; 0.01
                </when>
                <otherwise>
                  AND ABS(COALESCE(l.credit_amount, 0) - #{amount}) &lt; 0.01
                </otherwise>
              </choose>
            ORDER BY ABS(v.voucher_date - #{targetDate}), v.id, l.line_no
            LIMIT #{limit}
            </script>
            """)
    List<BankVoucherLineView> selectCandidateLines(@Param("accountCode") String accountCode,
                                                   @Param("from") LocalDate from,
                                                   @Param("to") LocalDate to,
                                                   @Param("targetDate") LocalDate targetDate,
                                                   @Param("direction") String direction,
                                                   @Param("amount") BigDecimal amount,
                                                   @Param("limit") int limit);

    /**
     * 企业侧「未匹配」分录（调节表 A'）：日期区间内、该账户前缀、POSTED、未被任何流水匹配。
     * <p>区间是 {@code [t0, t1]}，不截断会把首张对账单之前的历史全算成「企业已收银行未收」（坑 76）。
     */
    @Select("""
            SELECT v.id AS voucher_id, v.doc_no AS voucher_no, v.voucher_date AS voucher_date,
                   v.biz_type AS biz_type, v.biz_no AS biz_no,
                   l.id AS line_id, l.line_no AS line_no, l.summary AS summary,
                   l.subject_code AS subject_code,
                   COALESCE(l.debit_amount, 0) AS debit_amount,
                   COALESCE(l.credit_amount, 0) AS credit_amount
            FROM fin_voucher_line l
            JOIN fin_voucher v ON v.id = l.voucher_id AND v.deleted = FALSE
            WHERE l.deleted = FALSE
              AND v.status = 'POSTED'
              AND (l.subject_code = #{accountCode} OR l.subject_code LIKE CONCAT(#{accountCode}, '%'))
              AND v.voucher_date >= #{from}
              AND v.voucher_date <= #{to}
              AND NOT EXISTS (SELECT 1 FROM fin_bank_statement_line bl
                              WHERE bl.matched_line_id = l.id AND bl.deleted = FALSE)
            ORDER BY v.voucher_date, v.doc_no, l.line_no, l.id
            """)
    List<BankVoucherLineView> selectBookUnmatched(@Param("accountCode") String accountCode,
                                                  @Param("from") LocalDate from,
                                                  @Param("to") LocalDate to);

    /**
     * 银行侧「未匹配」流水（调节表 S'）：区间内、该账户前缀、{@code UNMATCHED}。
     * <p>{@code IGNORED} 不进（D8：忽略 = 这笔不需要对）。
     */
    @Select("""
            SELECT bl.* FROM fin_bank_statement_line bl
            WHERE bl.deleted = FALSE
              AND bl.match_status = 'UNMATCHED'
              AND (bl.account_code = #{accountCode} OR bl.account_code LIKE CONCAT(#{accountCode}, '%'))
              AND bl.trade_date >= #{from}
              AND bl.trade_date <= #{to}
            ORDER BY bl.trade_date, bl.statement_id, bl.seq
            """)
    List<FinBankStatementLine> selectBankUnmatched(@Param("accountCode") String accountCode,
                                                   @Param("from") LocalDate from,
                                                   @Param("to") LocalDate to);

    /**
     * 企业账面余额（借 − 贷）：POSTED、该账户前缀、凭证日期 ≤ asOf。
     * <p>{@code asOf = null} 表示「不设上界」（用于算全量余额）。
     * <p><b>不排除 {@code PERIOD_CLOSING}</b>：结转凭证把损益科目转平，从不碰 1002，
     * 排除它只会让「余额口径」与总账分叉（坑 67 的判据是「是否期间发生额口径」，这里是余额口径）。
     */
    @Select("""
            <script>
            SELECT COALESCE(SUM(COALESCE(l.debit_amount, 0) - COALESCE(l.credit_amount, 0)), 0)
            FROM fin_voucher_line l
            JOIN fin_voucher v ON v.id = l.voucher_id AND v.deleted = FALSE
            WHERE l.deleted = FALSE
              AND v.status = 'POSTED'
              AND (l.subject_code = #{accountCode} OR l.subject_code LIKE CONCAT(#{accountCode}, '%'))
              <if test="asOf != null">AND v.voucher_date &lt;= #{asOf}</if>
            </script>
            """)
    BigDecimal selectBookBalance(@Param("accountCode") String accountCode, @Param("asOf") LocalDate asOf);
}
