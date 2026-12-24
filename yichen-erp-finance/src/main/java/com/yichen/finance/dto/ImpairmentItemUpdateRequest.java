package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 修改计提行的可变现净值参数（M73 D17）。
 * <p>四项都是<b>单位（每件）金额</b>，不是比率（D4）。只有 {@code estimatedPrice} 允许为空表示「保持现值」，
 * 其余三项为空按 0 处理。
 * <p>只有 {@code DRAFT} 状态可以改；{@code generate} 重跑会覆盖这些手工值（D17，前端要提示）。
 */
@Data
public class ImpairmentItemUpdateRequest {

    /** 估计售价（单价）；填了就记为 {@code MANUAL} 来源 */
    private BigDecimal estimatedPrice;
    /** 单位销售费用 */
    private BigDecimal sellingExpense;
    /** 单位相关税费 */
    private BigDecimal taxAmount;
    /** 单位至完工估计成本 */
    private BigDecimal furtherCost;
    private String remark;
}
