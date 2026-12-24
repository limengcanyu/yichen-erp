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
    /** 序列号清单（M65，可选）：逗号/换行分隔，个数必须等于 quantity */
    private String serialNos;
    private String remark;
}
