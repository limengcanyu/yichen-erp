package com.yichen.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 产成品成本重估请求（M22-B 起，M22-C-3 分项化）。
 *
 * <p>调用方（MES）只说「哪个工单的成本到位了、总额多少」，入库量、台账行、在手量
 * 全部由 ERP 自己查——跨系统传这些数字只会在出库之后对不上。
 *
 * <p>金额分两层：{@code targetAmount} 是参与计算的**总额**；材料 / 人工 / 费用是**明细**，
 * 只用于单据留痕与备注，不参与差额计算（差额永远按总额算，明细对不上时不制造第二套口径）。
 */
@Data
public class CostAdjustRequest {

    /** 幂等键，约定 CA:{工单号}:{目标金额}；金额变了就是新请求（会再调整一次） */
    private String idempotencyKey;

    /** MES 工单号（= 完工入库流水的 biz_no） */
    private String workOrderNo;

    /**
     * 目标总成本（材料 + 人工 + 制造费用），不是单价。
     * 不传时退回 {@code materialCostAmount}（兼容 M22-B 的老调用方）。
     */
    private BigDecimal targetAmount;

    /** 材料成本明细；老调用方只传这一项时它同时充当目标总额 */
    private BigDecimal materialCostAmount;

    /** 人工成本明细（可选，仅留痕） */
    private BigDecimal laborCostAmount;

    /** 制造费用明细（可选，仅留痕） */
    private BigDecimal overheadCostAmount;
}
