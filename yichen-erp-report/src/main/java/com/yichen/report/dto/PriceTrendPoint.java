package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 某物料某月的采购价格汇总 */
@Data
public class PriceTrendPoint {
    private String month;
    private BigDecimal avgPrice;
    private BigDecimal minPrice;
    private BigDecimal maxPrice;
    private BigDecimal quantity;
    private BigDecimal amount;
    private long receiveCount;
}
