package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 待跟进清单的一行（M85）。
 *
 * <p>三类（设计 §6.3）：
 * <ul>
 *   <li>{@code BROKEN}：当前承诺已过期未兑现 —— 最该打</li>
 *   <li>{@code DUE_SOON}：承诺日在 N 天内 —— 提醒一下</li>
 *   <li>{@code NEVER}：已逾期但从来没催过 —— 漏催</li>
 * </ul>
 *
 * <p>{@link #outstanding} 用<b>今天的值</b>（{@code amount − settled_amount}），不做时点重放：
 * 清单回答的是「现在还有多少钱没收」，喊人去催的前提是这笔钱现在还欠着。
 * 这一点与账龄表刻意相反（账龄回答「某个时点欠多少」），改动前先读设计 §6.3。
 */
@Data
public class CollectionFollowUpRow {

    /** BROKEN / DUE_SOON / NEVER */
    private String kind;

    private Long receivableId;
    private String docNo;
    private Long customerId;
    private String customerName;

    /** 应收原始金额 */
    private BigDecimal amount;
    /** 今天口径未结额 */
    private BigDecimal outstanding;

    private LocalDate dueDate;
    /** 逾期天数（未到期为 0） */
    private Integer overdueDays;

    /** 当前承诺日；NEVER 行为 null */
    private LocalDate promiseDate;
    private BigDecimal promiseAmount;
    /** 承诺已过期天数；DUE_SOON 为 null */
    private Integer promiseOverdueDays;

    /** 最近一次催收日；NEVER 行为 null */
    private LocalDate lastCollectDate;
    private Integer collectCount;
}
