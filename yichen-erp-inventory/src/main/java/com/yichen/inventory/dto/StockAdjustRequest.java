package com.yichen.inventory.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 库存手动调整请求
 */
@Data
public class StockAdjustRequest {
    private Long materialId;
    private Long warehouseId;
    /** IN 入库 / OUT 出库 */
    private String direction;
    private BigDecimal quantity;
    private BigDecimal price;
    private String remark;
}
