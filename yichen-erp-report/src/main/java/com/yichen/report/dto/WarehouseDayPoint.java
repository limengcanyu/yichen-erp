package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/** 仓级某一日的结存点（前向填充后连续） */
@Data
public class WarehouseDayPoint {

    private LocalDate date;
    private BigDecimal qty = BigDecimal.ZERO;
    private BigDecimal value = BigDecimal.ZERO;

    public WarehouseDayPoint() {
    }

    public WarehouseDayPoint(LocalDate date, BigDecimal qty, BigDecimal value) {
        this.date = date;
        this.qty = qty;
        this.value = value;
    }
}
