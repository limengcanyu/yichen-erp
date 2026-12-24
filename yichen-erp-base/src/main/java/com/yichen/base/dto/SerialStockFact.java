package com.yichen.base.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 序列号在库事实（从 inv_stock 聚合而来，只读） */
@Data
public class SerialStockFact {
    private Long materialId;
    private String batchNo;
    private BigDecimal onHandQty;
    private Long warehouseId;
}
