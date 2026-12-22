package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 按客户聚合的应收快照（M47）：finance 只回答「这个客户欠多少、逾期多少」，
 * 「敞口多少、能不能再发」由 sales 侧组装（它才知道未交订单）。
 */
@Data
public class ReceivableCreditSnapshot {
    private Long customerId;
    /** 未结金额合计 = Σ(amount − settled_amount)，含未逾期 */
    private BigDecimal unsettledAmount;
    /** 逾期金额（due_date &lt; today 且未结清） */
    private BigDecimal overdueAmount;
    /** 逾期笔数 */
    private Integer overdueCount;
    /** 最长逾期天数（按最老一笔到期日算）；无逾期为 0 */
    private Integer maxOverdueDays;
    /** 未结清笔数（含未逾期） */
    private Integer openCount;
}
