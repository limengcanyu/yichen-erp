package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 存货跌价计提明细行（M73）。
 * <p>{@code priceSource}：{@code MANUAL} 手工 / {@code SALE_PRICE} 主数据售价 /
 * {@code DEAL_AVG} 近 12 月加权均价 / {@code DEAL_LAST} 最近成交 —— 财务必须看得见这个价从哪来（D5）。
 */
@Data
public class ImpairmentItemView {

    private Long id;
    private Long materialId;
    private String materialCode;
    private String materialName;
    private String unit;
    private String category;

    /** 期末结存数量（全桶：含质检/冻结） */
    private BigDecimal qty;
    /** 非限制量，仅展示，不参与计提 */
    private BigDecimal unrestrictedQty;

    /** 账面成本（流水累计净额，与总账 1405 同源） */
    private BigDecimal costAmount;
    /** 单位成本 = costAmount / qty */
    private BigDecimal costPrice;

    /** 估计售价（单价） */
    private BigDecimal estimatedPrice;
    private String priceSource;
    /** 单位销售费用 */
    private BigDecimal sellingExpense;
    /** 单位相关税费 */
    private BigDecimal taxAmount;
    /** 单位至完工估计成本 */
    private BigDecimal furtherCost;

    /** NRV 单价 = 估计售价 − 三项 */
    private BigDecimal nrvPrice;
    /** NRV 总额 = nrvPrice × qty */
    private BigDecimal nrvAmount;
    /** 应计提 = max(0, costAmount − nrvAmount) */
    private BigDecimal impairmentAmount;
}
