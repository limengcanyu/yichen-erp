package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** 库存周转汇总 */
@Data
public class TurnoverResponse {
    private LocalDate from;
    private LocalDate to;
    private long periodDays;
    private BigDecimal totalOutboundCost = BigDecimal.ZERO;
    private BigDecimal totalStockValue = BigDecimal.ZERO;
    private long materialCount;
    private long slowMovingCount;
    private List<TurnoverRow> rows = new ArrayList<>();
}
