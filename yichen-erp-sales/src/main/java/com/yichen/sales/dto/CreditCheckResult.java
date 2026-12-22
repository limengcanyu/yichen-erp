package com.yichen.sales.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 信用预检结果（M47）。前端据此画额度条并决定「保存/提交」是否置灰。
 *
 * <p>{@code allowed=false} 时 {@code message} 就是给销售看的话（含额度/已占/本单/超出四个数）；
 * {@code level=WARN} 时 {@code allowed=true}，文案放在 message 里由前端显示黄条。</p>
 */
@Data
public class CreditCheckResult {
    private boolean allowed;
    /** NONE 不控 / OK 额度内 / WARN 超限放行 / BLOCK 超限拒绝 / OVERDUE 逾期拒绝 */
    private String level;
    private BigDecimal limitAmount;
    /** 已占用 = 未结应收 + 已审核未交订单（不含本次） */
    private BigDecimal exposure;
    /** 当前可用 = 额度 − 已占用（可为负） */
    private BigDecimal available;
    private Integer overdueDays;
    private BigDecimal overdueAmount;
    private Integer overdueCount;
    private String message;
}
