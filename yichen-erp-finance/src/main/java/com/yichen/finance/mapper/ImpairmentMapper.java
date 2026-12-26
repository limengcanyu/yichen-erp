package com.yichen.finance.mapper;

import lombok.Data;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 存货跌价取数（M73）。finance 不依赖 inventory / base / sales 模块，所以直接 SQL 读表
 * —— 与 M41 {@code ProductionBackfillMapper}、M42 {@code StockAdjustBackfillMapper}、M40 {@code InventoryCostMapper} 同款做法。
 *
 * <p><b>三个刻意的写法</b>（改之前先看 {@code docs/inventory-impairment-design.md}）：</p>
 * <ul>
 *   <li><b>金额走 {@code CASE WHEN quantity > 0 ... ELSE -cost_amount} 的流水累计净额</b>（D1）：这是总账
 *       1405 的口径。换成 {@code inv_stock.quantity × cost_price}（M72 库龄用的台账口径）会让跌价准备与被备抵的
 *       存货金额不同源，真机已差约 896 元，计提出来的数在总账里找不到对应账面价值。</li>
 *   <li><b>不加 HAVING 过滤 {@code qty <= 0}</b>（D1 末段）：期末已发完的物料也要返回，由 Java 侧判定跳过并计数。
 *       取数层提前过滤会让 Java 侧的 skipped 计数变成死代码（AGENTS.md 坑 47）。</li>
 *   <li><b>{@code COALESCE(stock_status, 'UNRESTRICTED')}</b>：{@code stock_status} 历史行可能为 NULL
 *       （MES 质检引入的列），把它当成「不是非限制」会让整段结存算成 0 元非限制量（与 M72 同一个坑）。</li>
 * </ul>
 *
 * <p>{@code deleted = FALSE} 必须手写——{@code @Select} 不会自动带逻辑删除；租户条件由租户拦截器拼。</p>
 */
@Mapper
public interface ImpairmentMapper {

    /**
     * 期末结存 + 物料主数据 + 三级取价（D5 的第 2/3/4 级），一次查回。
     *
     * <p>{@code avg_price} 用<b>净额</b>算：退货在 M44 是 {@code returned_qty} 增量、不回减 {@code amount}
     * （AGENTS.md 坑 51 的口径），直接 {@code SUM(amount)/SUM(quantity)} 会让「卖 100 元退 90 件」的均价仍然是
     * 100 元。分子分母都要扣，分母 ≤ 0 时返回 NULL 让取价链继续往下走（D5 / Q15）。</p>
     *
     * <p>{@code price > 0} 而不是 {@code amount > 0}：0 元赠品行（quantity>0、amount=0）会把均价拉成 0，
     * 而「均价为 0」等于「一点都不值钱」，是灾难性的错价（坑 60 同族）。</p>
     *
     * @param toTime  期末日次日 00:00（开区间上界，与 M40 估值表同款）
     * @param from12m 期末日 − 12 个月，用于「近 12 月加权均价」
     * @param toDate  期末日次日（成交价只取期末之前，历史时点不能带进之后的价格）
     */
    @Select("SELECT t.material_id, "
            + "       MAX(m.code) AS material_code, MAX(m.name) AS material_name, "
            + "       MAX(m.unit) AS unit, MAX(m.category) AS category, "
            + "       MAX(m.sale_price) AS sale_price, "
            + "       COALESCE(SUM(t.quantity), 0) AS qty, "
            + "       COALESCE(SUM(CASE WHEN t.stock_status IS NULL OR t.stock_status = 'UNRESTRICTED' "
            + "                         THEN t.quantity ELSE 0 END), 0) AS unrestricted_qty, "
            + "       COALESCE(SUM(CASE WHEN t.trans_type = 'COST_REALIZED' THEN 0 "
            + "                         WHEN t.quantity > 0 THEN COALESCE(t.cost_amount, 0) "
            + "                         WHEN t.quantity < 0 THEN -COALESCE(t.cost_amount, 0) "
            + "                         ELSE COALESCE(t.cost_amount, 0) END), 0) AS cost_amount, "
            // 三级：近 12 月加权均价（扣退货）
            + "       (SELECT CASE WHEN SUM(di.quantity - COALESCE(di.returned_qty, 0)) > 0 "
            + "                    THEN (SUM(di.amount) - SUM(COALESCE(di.returned_qty, 0) * di.price)) "
            + "                         / SUM(di.quantity - COALESCE(di.returned_qty, 0)) END "
            + "          FROM sales_delivery_item di JOIN sales_delivery d ON d.id = di.delivery_id "
            + "         WHERE di.material_id = t.material_id AND di.deleted = FALSE AND d.deleted = FALSE "
            + "           AND d.status = 'APPROVED' AND di.price > 0 "
            + "           AND d.delivery_date >= #{from12m} AND d.delivery_date < #{toDate}) AS avg_price, "
            // 四级：不限时间的最近一次成交
            + "       (SELECT di.price FROM sales_delivery_item di JOIN sales_delivery d ON d.id = di.delivery_id "
            + "         WHERE di.material_id = t.material_id AND di.deleted = FALSE AND d.deleted = FALSE "
            + "           AND d.status = 'APPROVED' AND di.price > 0 AND d.delivery_date < #{toDate} "
            + "         ORDER BY d.delivery_date DESC, di.id DESC LIMIT 1) AS last_price "
            + "FROM inv_transaction t "
            + "LEFT JOIN base_material m ON m.id = t.material_id AND m.deleted = FALSE "
            + "WHERE t.deleted = FALSE "
            + "  AND COALESCE(t.trans_time, t.created_time) < #{toTime} "
            + "GROUP BY t.material_id "
            + "ORDER BY t.material_id")
    List<MaterialStockRow> selectMaterialStock(@Param("toTime") LocalDateTime toTime,
                                               @Param("from12m") LocalDate from12m,
                                               @Param("toDate") LocalDate toDate);

    /** 一个物料的期末结存 + 主数据 + 取价候选 */
    @Data
    class MaterialStockRow {
        private Long materialId;
        /** 物料已逻辑删除时为 null，展示层用「#id 已删除物料」兜底 */
        private String materialCode;
        private String materialName;
        private String unit;
        private String category;
        /** 主数据标准售价（D5 第 2 级） */
        private BigDecimal salePrice;
        /** 期末结存数量（全桶） */
        private BigDecimal qty;
        /** 非限制量，仅展示 */
        private BigDecimal unrestrictedQty;
        /** 账面成本（流水累计净额） */
        private BigDecimal costAmount;
        /** 近 12 月加权成交均价（D5 第 3 级） */
        private BigDecimal avgPrice;
        /** 最近一次成交价（D5 第 4 级） */
        private BigDecimal lastPrice;
    }
}
