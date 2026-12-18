package com.yichen.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 产成品成本重估请求（M22-B）。
 *
 * <p>调用方（MES）只说「哪个工单的材料成本到位了、总额多少」，入库量、台账行、在手量
 * 全部由 ERP 自己查——跨系统传这些数字只会在出库之后对不上。
 */
@Data
public class CostAdjustRequest {

    /** 幂等键，约定 CA:{工单号}:{目标金额}；金额变了就是新请求（会再调整一次） */
    private String idempotencyKey;

    /** MES 工单号（= 完工入库流水的 biz_no） */
    private String workOrderNo;

    /** 目标材料成本总额（> 0），不是单价 */
    private BigDecimal materialCostAmount;
}
