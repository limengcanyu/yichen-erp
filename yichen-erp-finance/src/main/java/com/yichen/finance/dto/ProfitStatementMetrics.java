package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 利润表顶部指标卡数据。全部由 rows 派生，不额外查库。
 * <p>比率为百分数：营业收入为 0 时返回 {@code null}（不是 0）——0 的含义是「有收入但没赚」，null 才是「没有分母」。
 */
@Data
public class ProfitStatementMetrics {
    private BigDecimal revenue = BigDecimal.ZERO;
    private BigDecimal revenueYtd = BigDecimal.ZERO;
    private BigDecimal cost = BigDecimal.ZERO;
    private BigDecimal costYtd = BigDecimal.ZERO;
    private BigDecimal grossProfit = BigDecimal.ZERO;
    private BigDecimal grossProfitYtd = BigDecimal.ZERO;
    private BigDecimal grossMargin;
    private BigDecimal grossMarginYtd;
    private BigDecimal operatingProfit = BigDecimal.ZERO;
    private BigDecimal operatingProfitYtd = BigDecimal.ZERO;
    private BigDecimal netProfit = BigDecimal.ZERO;
    private BigDecimal netProfitYtd = BigDecimal.ZERO;
    private BigDecimal netMargin;
    private BigDecimal netMarginYtd;
}
