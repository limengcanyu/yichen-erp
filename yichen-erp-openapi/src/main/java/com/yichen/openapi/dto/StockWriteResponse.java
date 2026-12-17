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
    /** true 表示幂等命中，本次未重复变动库存 */
    private boolean idempotent;
}
