package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** 采购价格趋势：按入库日期月份聚合 */
@Data
public class PriceTrendResponse {
    private Long materialId;
    private String materialCode;
    private String materialName;
    private String unit;
    private LocalDate from;
    private LocalDate to;
    private BigDecimal avgPrice = BigDecimal.ZERO;
    private BigDecimal totalQuantity = BigDecimal.ZERO;
    private BigDecimal totalAmount = BigDecimal.ZERO;
    private List<PriceTrendPoint> points = new ArrayList<>();
}
