package com.yichen.inventory.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 安全库存设置请求
 */
@Data
public class SafetyQtyRequest {
    private Long materialId;
    private Long warehouseId;
    private BigDecimal safetyQty;
}
