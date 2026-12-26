package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 付款排程候选（M101）：按供应商分组，组内按到期日升序。
 *
 * <p>汇总额（{@code totalUnsettled / dueCount / overdueCount}）**跟筛选走**，是页面内自证的数字，
 * 不与总账对账（坑 64；与存货估值表「汇总一律全量」刻意相反）。
 */
@Data
public class PaymentRunCandidates {
    private List<Group> groups;
    private BigDecimal totalUnsettled;
    private int dueCount;
    private int overdueCount;
    /** 口径基准日：逾期天数按它算，页面显示「截至 asOf」 */
    private LocalDate asOf;

    @Data
    public static class Group {
        private Long supplierId;
        private String supplierName;
        /** 该供应商未冲抵预付余额，**仅参考**（付款批不做自动抵扣，设计 D7） */
        private BigDecimal prepayBalance;
        private BigDecimal totalUnsettled;
        private List<Row> rows;
    }

    @Data
    public static class Row {
        /** 雪花 id 一律字符串：前端 id 声明为 string（M95–M100 契约） */
        private String payableId;
        private String docNo;
        private String bizType;
        private String bizNo;
        private LocalDate dueDate;
        /** 逾期天数用 int：Long 会被全局 ToStringSerializer 变成字符串，前端类型声明是 number */
        private int overdueDays;
        private BigDecimal amount;
        private BigDecimal settledAmount;
        private BigDecimal unsettledAmount;
        private BigDecimal suggestedAmount;
    }
}
