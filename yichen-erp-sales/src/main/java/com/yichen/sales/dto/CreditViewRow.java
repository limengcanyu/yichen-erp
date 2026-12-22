package com.yichen.sales.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 客户信用视图行（M47）。{@code usageRate} 允许 &gt; 100、{@code available} 允许为负——
 * 超限必须一眼看到，不能截断到 100。
 */
@Data
public class CreditViewRow {
    private Long customerId;
    private String code;
    private String name;
    private BigDecimal creditLimit;
    private String creditCheck;
    private Integer creditOverdueDays;
    private Integer creditDays;
    /** 未结应收 */
    private BigDecimal unsettledAmount;
    /** 已审核未交订单金额 */
    private BigDecimal openOrderAmount;
    /** 敞口 = 未结应收 + 未交订单 */
    private BigDecimal exposure;
    /** 可用 = 额度 − 敞口（额度 0 时为 null，表示不控） */
    private BigDecimal available;
    /** 占用率（%），额度 0 时为 null */
    private BigDecimal usageRate;
    private BigDecimal overdueAmount;
    private Integer maxOverdueDays;
    private Integer overdueCount;
    private Integer openReceivableCount;

    /** 明细抽屉（§7.2）：单客户视图 + 未结应收 + 未交订单 */
    @Data
    public static class Detail {
        private CreditViewRow snapshot;
        private List<ReceivableRow> receivables;
        private List<OpenOrderRow> openOrders;
    }

    @Data
    public static class ReceivableRow {
        private String docNo;
        private String bizNo;
        private LocalDate dueDate;
        private BigDecimal amount;
        private BigDecimal settledAmount;
        private BigDecimal unsettled;
        private String status;
        private Integer overdueDays;
    }

    @Data
    public static class OpenOrderRow {
        private String docNo;
        private LocalDate orderDate;
        private BigDecimal totalAmount;
        private BigDecimal remainingAmount;
        /** 还有剩余量的行数（不是数量合计：多物料不同单位不能相加） */
        private Integer remainingLines;
    }
}
