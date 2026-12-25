package com.yichen.finance.mapper;

import lombok.Data;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 科目明细账 / 总账取数（M74）。
 *
 * <p><b>三条 SQL 覆盖四类用途</b>：{@link #selectAggregate} 一条聚合同时服务「期初累计」
 * （from = null, to = from−1）、「区间行数探针 + 合计」（from, to）、「本年累计」（1-1, to）、
 * 「未来凭证」（to+1, null）——口径只有一处，不会出现「期初按一种算法、合计按另一种」。</p>
 *
 * <p><b>三个刻意的写法</b>（改之前先看 {@code docs/general-ledger-design.md}）：</p>
 * <ul>
 *   <li><b>凭证号 / 业务类型 / 业务单号全部取 {@code fin_voucher} 头</b>：{@code fin_voucher_line.doc_no}
 *       从来没被写过（真机 655 条全 NULL），取行表那一列一定是空号（D2）。</li>
 *   <li><b>排序 {@code voucher_date, doc_no, line_no, id}</b>：余额是累加量，顺序必须确定；
 *       少了 {@code id} 兜底，同日多张凭证的先后依赖 PG 物理顺序，同一请求两次可能出两套余额序列（D2）。</li>
 *   <li><b>含下级用编码前缀 {@code LIKE CONCAT(code,'%')}</b>：{@code fin_account} 没有层级字段，
 *       51 个科目全是 4 位码，前缀匹配对 4 位码只命中自身，不会误纳（D5）。</li>
 * </ul>
 *
 * <p><b>{@code deleted = FALSE} 必须手写</b>（{@code @Select} 不会自动带逻辑删除）；
 * 租户条件由租户拦截器自动拼接，不要手写。</p>
 *
 * <p>注意 {@code &lt;=} 必须写成 {@code &lt;=} 实体：注解里直接写 {@code <} 会让 XML 解析失败
 * （AGENTS.md 坑 128 同族），{@code >=} 在 XML 里合法，照原样写。</p>
 */
@Mapper
public interface LedgerMapper {

    /** 逐笔明细：区间内该科目的全部分录行（已排序，Service 侧滚动算余额） */
    @Select("""
            <script>
            SELECT v.voucher_date AS voucherDate, v.doc_no AS docNo, v.biz_type AS bizType,
                   v.biz_no AS bizNo, l.line_no AS lineNo, l.summary AS summary,
                   l.subject_code AS subjectCode, l.subject_name AS subjectName,
                   COALESCE(l.debit_amount, 0) AS debitAmount, COALESCE(l.credit_amount, 0) AS creditAmount
            FROM fin_voucher v
            JOIN fin_voucher_line l ON l.voucher_id = v.id AND l.deleted = FALSE
            WHERE v.deleted = FALSE
              AND v.status = 'POSTED'
              <choose>
                <when test="includeChildren">AND l.subject_code LIKE CONCAT(#{code}, '%')</when>
                <otherwise>AND l.subject_code = #{code}</otherwise>
              </choose>
              <if test="fromDate != null">AND v.voucher_date >= #{fromDate}</if>
              <if test="toDate != null">AND v.voucher_date &lt;= #{toDate}</if>
            ORDER BY v.voucher_date, v.doc_no, l.line_no, l.id
            </script>
            """)
    List<LedgerLine> selectRows(@Param("code") String code,
                               @Param("includeChildren") boolean includeChildren,
                               @Param("fromDate") LocalDate fromDate,
                               @Param("toDate") LocalDate toDate);

    /**
     * 区间聚合：行数 + 借方合计 + 贷方合计。
     * 期初传 {@code (null, from−1)}、年累计传 {@code (1-1, to)}、未来凭证传 {@code (to+1, null)}。
     */
    @Select("""
            <script>
            SELECT COUNT(*) AS cnt,
                   COALESCE(SUM(COALESCE(l.debit_amount, 0)), 0) AS debit,
                   COALESCE(SUM(COALESCE(l.credit_amount, 0)), 0) AS credit
            FROM fin_voucher v
            JOIN fin_voucher_line l ON l.voucher_id = v.id AND l.deleted = FALSE
            WHERE v.deleted = FALSE
              AND v.status = 'POSTED'
              <choose>
                <when test="includeChildren">AND l.subject_code LIKE CONCAT(#{code}, '%')</when>
                <otherwise>AND l.subject_code = #{code}</otherwise>
              </choose>
              <if test="fromDate != null">AND v.voucher_date >= #{fromDate}</if>
              <if test="toDate != null">AND v.voucher_date &lt;= #{toDate}</if>
            </script>
            """)
    LedgerAggregate selectAggregate(@Param("code") String code,
                                    @Param("includeChildren") boolean includeChildren,
                                    @Param("fromDate") LocalDate fromDate,
                                    @Param("toDate") LocalDate toDate);

    /** 按月汇总（总账）：月份 / 本月借 / 本月贷 / 当月凭证张数 */
    @Select("""
            <script>
            SELECT TO_CHAR(v.voucher_date, 'YYYY-MM') AS month,
                   COALESCE(SUM(COALESCE(l.debit_amount, 0)), 0) AS debit,
                   COALESCE(SUM(COALESCE(l.credit_amount, 0)), 0) AS credit,
                   COUNT(DISTINCT v.id) AS voucherCount
            FROM fin_voucher v
            JOIN fin_voucher_line l ON l.voucher_id = v.id AND l.deleted = FALSE
            WHERE v.deleted = FALSE
              AND v.status = 'POSTED'
              <choose>
                <when test="includeChildren">AND l.subject_code LIKE CONCAT(#{code}, '%')</when>
                <otherwise>AND l.subject_code = #{code}</otherwise>
              </choose>
              <if test="fromDate != null">AND v.voucher_date >= #{fromDate}</if>
              <if test="toDate != null">AND v.voucher_date &lt;= #{toDate}</if>
            GROUP BY TO_CHAR(v.voucher_date, 'YYYY-MM')
            ORDER BY 1
            </script>
            """)
    List<LedgerMonthAgg> selectMonthly(@Param("code") String code,
                                       @Param("includeChildren") boolean includeChildren,
                                       @Param("fromDate") LocalDate fromDate,
                                       @Param("toDate") LocalDate toDate);

    /** 逐笔行（DB 原始列，{@code direction} / {@code balance} 由 Service 计算） */
    @Data
    class LedgerLine {
        private LocalDate voucherDate;
        private String docNo;
        private String bizType;
        private String bizNo;
        private Integer lineNo;
        private String summary;
        private String subjectCode;
        private String subjectName;
        private BigDecimal debitAmount;
        private BigDecimal creditAmount;
    }

    /** 区间聚合结果 */
    @Data
    class LedgerAggregate {
        private Long cnt;
        private BigDecimal debit;
        private BigDecimal credit;
    }

    /** 按月聚合结果 */
    @Data
    class LedgerMonthAgg {
        private String month;
        private BigDecimal debit;
        private BigDecimal credit;
        private Integer voucherCount;
    }
}
