package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** 按仓库存趋势的一行 = 一个仓 */
@Data
public class WarehouseTrendRow {

    private Long warehouseId;
    private String warehouseCode;
    /** 仓库名；warehouseId = 0 时为「未指定仓」 */
    private String warehouseName;
    /** 脏数据标记：流水/台账的 warehouse_id 为空，归 0 号仓单列，不并入任何真实仓 */
    private Boolean unspecified = Boolean.FALSE;

    /** 期末（to 当天，前向填充）非限制结存 */
    private BigDecimal endQty = BigDecimal.ZERO;
    private BigDecimal endQcQty = BigDecimal.ZERO;
    private BigDecimal endBlockedQty = BigDecimal.ZERO;
    /** 期末结存金额 */
    private BigDecimal endValue = BigDecimal.ZERO;
    /** 区间平均库存金额 = Σ日终金额 ÷ 天数 */
    private BigDecimal avgValue = BigDecimal.ZERO;
    /** 区间销货成本 = Σ SALE_OUT 出库流水的 |cost_amount|（按流水 warehouse_id 归仓） */
    private BigDecimal saleCost = BigDecimal.ZERO;
    /** 周转天数 = saleCost ÷ avgValue × periodDays；avgValue 或 saleCost 为 0 时为 null（不是 0、不是 ∞） */
    private BigDecimal turnoverDays;
    /** 期末金额占全部仓的比例（%） */
    private BigDecimal sharePercent = BigDecimal.ZERO;

    /** 前向填充后的每日结存序列 */
    private List<WarehouseDayPoint> points = new ArrayList<>();
}
