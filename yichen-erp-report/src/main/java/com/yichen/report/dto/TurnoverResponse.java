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
    /** 期间平均库存金额合计（按物料快照均值求和） */
    private BigDecimal totalAvgStockValue = BigDecimal.ZERO;
    /** 有多少物料的平均库存来自真实快照 */
    private long snapshotMaterialCount;
    /** 本次查询是否回补了历史快照，以及回补条数 */
    private int backfilled;
    private long materialCount;
    private long slowMovingCount;
    private List<TurnoverRow> rows = new ArrayList<>();
}
