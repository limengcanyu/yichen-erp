package com.yichen.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 开放平台库存写结果 */
@Data
public class StockWriteResponse {
    private String bizNo;
    private Long materialId;
    private Long warehouseId;
    private BigDecimal quantity;
    /** 变动后的结存数量（出入库都指该批次的余量；跨批出库时为最后一批的余量） */
    private BigDecimal balanceQty;
    /** 实际动到的批次（出库跨批时有值，逗号串；M16-B） */
    private String batchNos;

    /**
     * 本笔单位成本（M21-A）：出库为跨批加权均价，入库为落账价。
     * 跨批不同价时金额以 {@link #costAmount} 为准。
     */
    private BigDecimal unitCost;

    /** 本笔成本总额（正数，M21-A）：出库 Σ(批数量 × 批成本)，入库 落账价 × 数量 */
    private BigDecimal costAmount;

    /** true 表示幂等命中，本次未重复变动库存 */
    private boolean idempotent;
}
