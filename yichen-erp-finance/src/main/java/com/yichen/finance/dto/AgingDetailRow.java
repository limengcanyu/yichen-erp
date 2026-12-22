package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 账龄明细的一行（一张未结单据在 asOf 时点的样子）。
 *
 * <p><b>刻意不返回 status</b>：单据表的 status 是「当前」状态（SETTLED / PARTIAL），
 * 历史时点查询下会出现「状态=已结清、未结=6000」的自相矛盾。结清与否看 outstanding 即可
 * （asOf 时点已结清的行根本不会出现在结果里）。
 */
@Data
public class AgingDetailRow {

    /** 应收 / 应付单 id */
    private Long id;
    private String docNo;
    /** 业务类型：SALES_DELIVERY / PURCHASE_RECEIVE / … */
    private String bizType;
    /** 业务单号 */
    private String bizNo;
    /** 业务日期（asOf 之后的回退值） */
    private LocalDate bizDate;
    private LocalDate dueDate;

    /** 原始金额（当前口径，无历史；见设计 §10 风险 1） */
    private BigDecimal amount;
    /** asOf 时点已核销金额（靠核销流水重放，口径③） */
    private BigDecimal settledAmount;
    /** 未结 = amount − settledAmount（asOf 时点） */
    private BigDecimal outstanding;

    /** 账龄天数 = asOf − 基准日（basis 决定基准日），负数归 0 */
    private int ageDays;
    /** 逾期天数 = asOf − dueDate，未逾期为 0 */
    private int overdueDays;
}
