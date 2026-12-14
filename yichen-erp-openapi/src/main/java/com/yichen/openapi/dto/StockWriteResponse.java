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
    /** 变动后的结存数量 */
    private BigDecimal balanceQty;
    /** true 表示幂等命中，本次未重复变动库存 */
    private boolean idempotent;
}
