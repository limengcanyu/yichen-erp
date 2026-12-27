package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 按仓库存趋势（M113）。
 *
 * <p>回答「哪个仓压了多少货、周转多快」。数据来自 `inv_stock_daily_wh`（仓级日快照），
 * 前向填充后的每日序列放在行内 `points`。
 */
@Data
public class WarehouseTrendResponse {

    private LocalDate from;
    private LocalDate to;
    private long periodDays;
    /** 本次查询回补的历史快照条数（物料级，仓级同步写入） */
    private int backfilled;

    /** 期末金额合计（含「未指定仓」行） */
    private BigDecimal totalEndValue = BigDecimal.ZERO;
    /** 区间平均库存金额合计 */
    private BigDecimal totalAvgValue = BigDecimal.ZERO;
    /** 区间销货成本合计 */
    private BigDecimal totalSaleCost = BigDecimal.ZERO;

    private List<WarehouseTrendRow> rows = new ArrayList<>();
}
