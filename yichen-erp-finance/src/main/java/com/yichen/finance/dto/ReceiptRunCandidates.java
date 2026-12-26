package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 收款排程候选（M102）：按客户分组，组内按到期日升序。
 *
 * <p>汇总额（{@code totalUnsettled / dueCount / overdueCount}）**跟筛选走**，页面内自证，
 * 不与总账对账（坑 64；与存货估值表「汇总一律全量」刻意相反）。
 */
@Data
public class ReceiptRunCandidates {
    private List<Group> groups;
    private BigDecimal totalUnsettled;
    private int dueCount;
    private int overdueCount;
    /** 口径基准日：逾期天数按它算 */
    private LocalDate asOf;

    @Data
    public static class Group {
        private Long customerId;
        private String customerName;
        private BigDecimal totalUnsettled;
        private List<Row> rows;
    }

    @Data
    public static class Row {
        /** 雪花 id 一律字符串：前端 id 声明为 string（M95–M100 契约） */
        private String receivableId;
        private String docNo;
        private String bizType;
        private String bizNo;
        private LocalDate dueDate;
        /** 逾期天数用 int：Long 会被全局 ToStringSerializer 变成字符串（M101 §12 第 3 条） */
        private int overdueDays;
        private BigDecimal amount;
        private BigDecimal settledAmount;
        private BigDecimal unsettledAmount;
        private BigDecimal suggestedAmount;

        // ---- 催收概况（M85 读时派生值，只读展示，不参与金额计算；设计 D17）----
        private Integer collectCount;
        private LocalDate lastCollectDate;
        private LocalDate promiseDate;
        private BigDecimal promiseAmount;
        /** NONE / PENDING / KEPT / BROKEN */
        private String promiseStatus;
        private Integer promiseDays;
    }
}
