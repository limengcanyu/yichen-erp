package com.yichen.inventory.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.inventory.entity.InvStockDailyWh;
import lombok.Data;
import org.apache.ibatis.annotations.Select;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

public interface InvStockDailyWhMapper extends BaseMapper<InvStockDailyWh> {

    /**
     * 按仓按日聚合 [from, to] 的仓级快照（M113）。
     *
     * <p>报表只关心「每仓每天一共多少」，拉物料明细再在 Java 求和是白花内存；
     * 聚合后行数是「仓 × 天」量级（真机 4 仓 × 30 天 = 120 行）。
     * 列名不写别名，靠 `map-underscore-to-camel-case: true` 映射到 {@link DayTotal}。
     */
    @Select("SELECT warehouse_id, stat_date, SUM(quantity) AS quantity, SUM(qc_qty) AS qc_qty, "
            + "SUM(blocked_qty) AS blocked_qty, SUM(stock_value) AS stock_value "
            + "FROM inv_stock_daily_wh "
            + "WHERE stat_date BETWEEN #{from} AND #{to} "
            + "GROUP BY warehouse_id, stat_date "
            + "ORDER BY warehouse_id, stat_date")
    List<DayTotal> sumByWarehouseDay(LocalDate from, LocalDate to);

    /**
     * 取 {@code from} 之前「每仓每物料最后一条」再聚合到「仓 + 日」（M113 前向填充的初值来源）。
     *
     * <p>必须先按物料取最近一条再求和，不能先按仓日聚合再取最后一天——
     * 物料 A 最后出现在 3 日、物料 B 出现在 5 日，只看「最后一天」会把 A 算丢。
     */
    @Select("SELECT w.warehouse_id, w.stat_date, SUM(w.quantity) AS quantity, SUM(w.qc_qty) AS qc_qty, "
            + "SUM(w.blocked_qty) AS blocked_qty, SUM(w.stock_value) AS stock_value "
            + "FROM inv_stock_daily_wh w "
            + "WHERE w.stat_date < #{from} AND w.stat_date = ("
            + "  SELECT MAX(x.stat_date) FROM inv_stock_daily_wh x "
            + "  WHERE x.warehouse_id = w.warehouse_id AND x.material_id = w.material_id "
            + "    AND x.tenant_id = w.tenant_id AND x.stat_date < #{from}) "
            + "GROUP BY w.warehouse_id, w.stat_date "
            + "ORDER BY w.warehouse_id")
    List<DayTotal> lastBeforeByWarehouse(LocalDate from);

    /** 仓级日汇总投影：承接聚合结果，不是实体 */
    @Data
    class DayTotal {
        private Long warehouseId;
        private LocalDate statDate;
        private BigDecimal quantity;
        private BigDecimal qcQty;
        private BigDecimal blockedQty;
        private BigDecimal stockValue;
    }
}
