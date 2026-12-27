package com.yichen;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.entity.InvStock;
import com.yichen.inventory.entity.InvStockDaily;
import com.yichen.inventory.entity.InvStockDailyWh;
import com.yichen.inventory.entity.InvTransaction;
import com.yichen.inventory.mapper.InvStockDailyMapper;
import com.yichen.inventory.mapper.InvStockDailyWhMapper;
import com.yichen.inventory.mapper.InvStockMapper;
import com.yichen.inventory.mapper.InvTransactionMapper;
import com.yichen.inventory.service.StockDailyService;
import com.yichen.report.dto.WarehouseTrendResponse;
import com.yichen.report.dto.WarehouseTrendRow;
import com.yichen.report.service.AnalysisService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M113 库存日快照细化到仓库：仓级双写、回补口径、前向填充、按仓趋势报表。
 *
 * <p>头号不变量：任一 (日期, 物料) 上 Σ仓 == 物料级（数量 / 质检 / 冻结 / 金额）。
 * 设计见 docs/stock-daily-warehouse-design.md。
 */
class StockDailyWarehouseTest extends PostgresIntegrationTest {

    @Autowired private StockDailyService dailyService;
    @Autowired private AnalysisService analysisService;
    @Autowired private InvStockMapper stockMapper;
    @Autowired private InvStockDailyMapper dailyMapper;
    @Autowired private InvStockDailyWhMapper dailyWhMapper;
    @Autowired private InvTransactionMapper transactionMapper;

    private static final Long MATERIAL = 99101L;
    private static final Long MATERIAL2 = 99102L;
    private static final Long MATERIAL3 = 99103L;
    private static final Long W1 = 99001L;
    private static final Long W2 = 99002L;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        for (Long m : List.of(MATERIAL, MATERIAL2, MATERIAL3)) {
            dailyWhMapper.delete(new LambdaQueryWrapper<InvStockDailyWh>().eq(InvStockDailyWh::getMaterialId, m));
            dailyMapper.delete(new LambdaQueryWrapper<InvStockDaily>().eq(InvStockDaily::getMaterialId, m));
            transactionMapper.delete(new LambdaQueryWrapper<InvTransaction>().eq(InvTransaction::getMaterialId, m));
            stockMapper.delete(new LambdaQueryWrapper<InvStock>().eq(InvStock::getMaterialId, m));
        }
    }

    // ---------------- 造数 ----------------

    private void putStock(Long materialId, Long warehouseId, String qty, String cost) {
        putStock(materialId, warehouseId, qty, "0", "0", cost);
    }

    private void putStock(Long materialId, Long warehouseId, String qty, String qc, String blocked, String cost) {
        InvStock s = new InvStock();
        s.setMaterialId(materialId);
        s.setWarehouseId(warehouseId);
        s.setBatchNo("DEFAULT");
        s.setQuantity(new BigDecimal(qty));
        s.setQcQty(new BigDecimal(qc));
        s.setBlockedQty(new BigDecimal(blocked));
        s.setCostPrice(new BigDecimal(cost));
        s.setDeleted(false);
        stockMapper.insert(s);
    }

    private void addTx(Long materialId, Long warehouseId, String transType, String qty, String cost,
                       String stockStatus, LocalDateTime time) {
        InvTransaction tx = new InvTransaction();
        tx.setMaterialId(materialId);
        tx.setWarehouseId(warehouseId);
        tx.setBatchNo("DEFAULT");
        tx.setTransType(transType);
        tx.setStockStatus(stockStatus);
        tx.setQuantity(new BigDecimal(qty));
        tx.setCostAmount(new BigDecimal(cost));
        tx.setTransTime(time);
        tx.setCreatedTime(time);
        tx.setDeleted(false);
        transactionMapper.insert(tx);
    }

    private void setQty(Long materialId, Long warehouseId, String qty) {
        InvStock s = stockMapper.selectOne(new LambdaQueryWrapper<InvStock>()
                .eq(InvStock::getMaterialId, materialId)
                .eq(InvStock::getWarehouseId, warehouseId)
                .last("LIMIT 1"));
        assertNotNull(s, "台账行应存在");
        s.setQuantity(new BigDecimal(qty));
        stockMapper.updateById(s);
    }

    private List<InvStockDailyWh> whRows(Long materialId, LocalDate date) {
        return dailyWhMapper.selectList(new LambdaQueryWrapper<InvStockDailyWh>()
                .eq(InvStockDailyWh::getMaterialId, materialId)
                .eq(InvStockDailyWh::getStatDate, date));
    }

    private InvStockDaily dailyRow(Long materialId, LocalDate date) {
        List<InvStockDaily> rows = dailyMapper.selectList(new LambdaQueryWrapper<InvStockDaily>()
                .eq(InvStockDaily::getMaterialId, materialId)
                .eq(InvStockDaily::getStatDate, date));
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** Σ仓 == 物料级（数量 / 质检 / 冻结 / 金额），物料级缺行时视为 0 */
    private void assertWhSumsMatchDaily(Long materialId, LocalDate date) {
        InvStockDaily daily = dailyRow(materialId, date);
        BigDecimal dQty = daily == null ? BigDecimal.ZERO : daily.getQuantity();
        BigDecimal dQc = daily == null ? BigDecimal.ZERO : daily.getQcQty();
        BigDecimal dBlocked = daily == null ? BigDecimal.ZERO : daily.getBlockedQty();
        BigDecimal dValue = daily == null ? BigDecimal.ZERO : daily.getStockValue();
        BigDecimal wQty = BigDecimal.ZERO;
        BigDecimal wQc = BigDecimal.ZERO;
        BigDecimal wBlocked = BigDecimal.ZERO;
        BigDecimal wValue = BigDecimal.ZERO;
        for (InvStockDailyWh row : whRows(materialId, date)) {
            wQty = wQty.add(row.getQuantity());
            wQc = wQc.add(row.getQcQty());
            wBlocked = wBlocked.add(row.getBlockedQty());
            wValue = wValue.add(row.getStockValue());
        }
        assertEquals(0, dQty.compareTo(wQty), "数量 Σ仓 != 物料级 @ " + date);
        assertEquals(0, dQc.compareTo(wQc), "质检 Σ仓 != 物料级 @ " + date);
        assertEquals(0, dBlocked.compareTo(wBlocked), "冻结 Σ仓 != 物料级 @ " + date);
        assertEquals(0, dValue.compareTo(wValue), "金额 Σ仓 != 物料级 @ " + date);
    }

    private Map<Long, WarehouseTrendRow> reportRows(LocalDate from, LocalDate to, List<Long> weekIds) {
        WarehouseTrendResponse resp = analysisService.warehouseTrend(from, to, weekIds);
        return resp.getRows().stream()
                .collect(Collectors.toMap(WarehouseTrendRow::getWarehouseId, r -> r, (a, b) -> a));
    }

    // ---------------- T1 / T2 ----------------

    @Test
    @DisplayName("T1 capture 双写：仓级按仓分行，Σ仓 == 物料级")
    void captureWritesBothLevels() {
        putStock(MATERIAL, W1, "10", "5");
        putStock(MATERIAL, W2, "20", "3");
        LocalDate date = LocalDate.of(2026, 12, 10);
        dailyService.capture(date, MATERIAL);

        List<InvStockDailyWh> rows = whRows(MATERIAL, date);
        assertEquals(2, rows.size(), "两个仓各一行");
        assertEquals(1, dailyMapper.selectList(new LambdaQueryWrapper<InvStockDaily>()
                .eq(InvStockDaily::getMaterialId, MATERIAL)).size(), "物料级仍只有一行");
        assertWhSumsMatchDaily(MATERIAL, date);
        assertEquals(0, new BigDecimal("110.0000").compareTo(dailyRow(MATERIAL, date).getStockValue()));
    }

    @Test
    @DisplayName("T2 只变目标仓：另一仓行一字不动")
    void captureOnlyTouchesTargetWarehouse() {
        putStock(MATERIAL, W1, "10", "5");
        putStock(MATERIAL, W2, "20", "3");
        LocalDate date = LocalDate.of(2026, 12, 10);
        dailyService.capture(date, MATERIAL);
        setQty(MATERIAL, W2, "30");
        dailyService.capture(date, MATERIAL);

        List<InvStockDailyWh> rows = whRows(MATERIAL, date);
        WarehouseAware wh = new WarehouseAware(rows);
        assertEquals(0, new BigDecimal("10").compareTo(wh.qty(W1)));
        assertEquals(0, new BigDecimal("30").compareTo(wh.qty(W2)));
        assertWhSumsMatchDaily(MATERIAL, date);
    }

    private static class WarehouseAware {
        private final List<InvStockDailyWh> rows;

        WarehouseAware(List<InvStockDailyWh> rows) { this.rows = rows; }

        BigDecimal qty(Long warehouseId) {
            return rows.stream().filter(r -> warehouseId.equals(r.getWarehouseId()))
                    .map(InvStockDailyWh::getQuantity).findFirst().orElse(BigDecimal.ZERO);
        }
    }

    // ---------------- T3 / T4 / T8 ----------------

    @Test
    @DisplayName("T3 区间回补逐日对齐：每一天 Σ仓 == 物料级")
    void backfillMatchesDailyEveryDay() {
        addTx(MATERIAL, W1, "PUR_IN", "10", "50", null, LocalDateTime.of(2026, 12, 1, 9, 0));
        addTx(MATERIAL, W2, "PUR_IN", "4", "20", null, LocalDateTime.of(2026, 12, 2, 9, 0));
        addTx(MATERIAL, W1, "SALE_OUT", "-2", "-10", null, LocalDateTime.of(2026, 12, 3, 9, 0));

        dailyService.backfill(LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 3));
        for (int day = 1; day <= 3; day++) {
            assertWhSumsMatchDaily(MATERIAL, LocalDate.of(2026, 12, day));
        }
    }

    @Test
    @DisplayName("T4 有台账无流水：物料级落 0 行、仓级不落行，Σ 仍相等")
    void noFlowMaterialKeepsBothLevelsConsistent() {
        putStock(MATERIAL3, W1, "5", "2");
        dailyService.backfill(LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 2));
        assertTrue(whRows(MATERIAL3, LocalDate.of(2026, 12, 1)).isEmpty(), "无流水不应造仓级行");
        assertWhSumsMatchDaily(MATERIAL3, LocalDate.of(2026, 12, 1));
    }

    @Test
    @DisplayName("T8 回补幂等：跑两次行数不变，精确值不被覆盖")
    void backfillIsIdempotent() {
        addTx(MATERIAL, W1, "PUR_IN", "10", "50", null, LocalDateTime.of(2026, 12, 1, 9, 0));
        addTx(MATERIAL, W2, "PUR_IN", "4", "20", null, LocalDateTime.of(2026, 12, 2, 9, 0));
        LocalDate from = LocalDate.of(2026, 12, 1);
        LocalDate to = LocalDate.of(2026, 12, 2);
        dailyService.backfill(from, to);
        int first = dailyWhMapper.selectList(new LambdaQueryWrapper<InvStockDailyWh>()
                .eq(InvStockDailyWh::getMaterialId, MATERIAL)).size();
        dailyService.backfill(from, to);
        int second = dailyWhMapper.selectList(new LambdaQueryWrapper<InvStockDailyWh>()
                .eq(InvStockDailyWh::getMaterialId, MATERIAL)).size();
        assertEquals(first, second, "回补应幂等");
    }

    // ---------------- T5 / T6 / T15 ----------------

    @Test
    @DisplayName("T5 出清当天写 0 行：次日报表为 0，不残留出清前的旧值")
    void clearOutWritesZeroRowAndStopsForwardFill() {
        putStock(MATERIAL, W1, "10", "5");
        LocalDate day1 = LocalDate.of(2026, 12, 10);
        LocalDate day2 = LocalDate.of(2026, 12, 11);
        dailyService.capture(day1, MATERIAL);
        setQty(MATERIAL, W1, "0");
        dailyService.capture(day2, MATERIAL);

        List<InvStockDailyWh> rows = whRows(MATERIAL, day2);
        assertEquals(1, rows.size(), "出清当天必须留一行 0 打断前向填充");
        assertEquals(0, BigDecimal.ZERO.compareTo(rows.get(0).getQuantity()));

        Map<Long, WarehouseTrendRow> report = reportRows(day2, day2, null);
        WarehouseTrendRow row = report.get(W1);
        assertNotNull(row, "仓级行应出现在报表");
        assertEquals(0, BigDecimal.ZERO.compareTo(row.getEndValue()), "出清后期末金额必须是 0");
    }

    @Test
    @DisplayName("T6 前向填充：只在 1 日有快照，查 3 日取 1 日的值")
    void forwardFillTakesLastBefore() {
        putStock(MATERIAL, W1, "10", "5");
        LocalDate day1 = LocalDate.of(2026, 12, 1);
        dailyService.capture(day1, MATERIAL);
        Map<Long, WarehouseTrendRow> report = reportRows(day1, LocalDate.of(2026, 12, 3), null);
        WarehouseTrendRow row = report.get(W1);
        assertNotNull(row);
        assertEquals(3, row.getPoints().size());
        assertEquals(0, new BigDecimal("50").compareTo(row.getEndValue()), "3 日期末仍是 1 日的 50");
        assertEquals(0, new BigDecimal("50").compareTo(row.getPoints().get(2).getValue()));
    }

    @Test
    @DisplayName("T15 无台账行的仓不落行")
    void noRowsForWarehouseWithoutStock() {
        putStock(MATERIAL, W1, "10", "5");
        dailyService.capture(LocalDate.of(2026, 12, 10), MATERIAL);
        List<InvStockDailyWh> rows = whRows(MATERIAL, LocalDate.of(2026, 12, 10));
        assertEquals(1, rows.size(), "只在 W1 有台账，不应给 W2 造 0 行");
        assertEquals(W1, rows.get(0).getWarehouseId());
    }

    // ---------------- T7 / T14 ----------------

    @Test
    @DisplayName("T7 质检/冻结数量落在正确仓，金额三状态共同承担")
    void statusColumnsSplitByWarehouse() {
        putStock(MATERIAL, W1, "5", "2", "1", "4");
        putStock(MATERIAL, W2, "3", "0", "0", "4");
        LocalDate date = LocalDate.of(2026, 12, 10);
        dailyService.capture(date, MATERIAL);

        Map<Long, InvStockDailyWh> byWh = whRows(MATERIAL, date).stream()
                .collect(Collectors.toMap(InvStockDailyWh::getWarehouseId, r -> r));
        assertEquals(0, new BigDecimal("5").compareTo(byWh.get(W1).getQuantity()));
        assertEquals(0, new BigDecimal("2").compareTo(byWh.get(W1).getQcQty()));
        assertEquals(0, new BigDecimal("1").compareTo(byWh.get(W1).getBlockedQty()));
        assertEquals(0, new BigDecimal("32").compareTo(byWh.get(W1).getStockValue()), "(5+2+1)×4");
        assertEquals(0, new BigDecimal("12").compareTo(byWh.get(W2).getStockValue()));
        assertWhSumsMatchDaily(MATERIAL, date);
    }

    @Test
    @DisplayName("T14 warehouse_id 为空/0 归「未指定仓」，不并入真实仓")
    void unspecifiedWarehouseIsSeparateRow() {
        putStock(MATERIAL, W1, "10", "5");
        putStock(MATERIAL2, 0L, "4", "5");
        LocalDate date = LocalDate.of(2026, 12, 10);
        dailyService.capture(date, MATERIAL);
        dailyService.capture(date, MATERIAL2);

        Map<Long, WarehouseTrendRow> report = reportRows(date, date, null);
        assertNotNull(report.get(0L), "未指定仓应单列一行");
        assertTrue(report.get(0L).getUnspecified());
        assertEquals(0, new BigDecimal("20").compareTo(report.get(0L).getEndValue()));
        assertEquals(0, new BigDecimal("50").compareTo(report.get(W1).getEndValue()), "真实仓不被脏行污染");
        // 未指定仓恒排最后
        List<WarehouseTrendRow> rows = analysisService.warehouseTrend(date, date, null).getRows();
        assertTrue(rows.get(rows.size() - 1).getUnspecified(), "未指定仓应排最后");
    }

    @Test
    @DisplayName("T16 分布未知日不双计：真实仓归 0，合计等于物料级")
    void unknownDistributionDayDoesNotDoubleCount() {
        // 第一天：物料在 W1；第二天：只有未指定仓行（模拟历史 capture 没有仓分布、V95 整日归未指定仓）
        putStock(MATERIAL, W1, "10", "5");
        LocalDate day1 = LocalDate.of(2026, 12, 10);
        LocalDate day2 = LocalDate.of(2026, 12, 11);
        dailyService.capture(day1, MATERIAL);
        // 第二天整批改为「未指定仓」：物料级照旧 10 件，仓级只有 0 号仓行
        dailyMapper.delete(new LambdaQueryWrapper<InvStockDaily>()
                .eq(InvStockDaily::getMaterialId, MATERIAL).eq(InvStockDaily::getStatDate, day2));
        dailyWhMapper.delete(new LambdaQueryWrapper<InvStockDailyWh>()
                .eq(InvStockDailyWh::getMaterialId, MATERIAL).eq(InvStockDailyWh::getStatDate, day2));
        InvStockDaily d2 = new InvStockDaily();
        d2.setMaterialId(MATERIAL);
        d2.setStatDate(day2);
        d2.setQuantity(new BigDecimal("10"));
        d2.setStockValue(new BigDecimal("50"));
        dailyMapper.insert(d2);
        InvStockDailyWh w2 = new InvStockDailyWh();
        w2.setWarehouseId(0L);
        w2.setMaterialId(MATERIAL);
        w2.setStatDate(day2);
        w2.setQuantity(new BigDecimal("10"));
        w2.setStockValue(new BigDecimal("50"));
        dailyWhMapper.insert(w2);

        WarehouseTrendResponse resp = analysisService.warehouseTrend(day1, day2, null);
        Map<Long, WarehouseTrendRow> report = resp.getRows().stream()
                .collect(Collectors.toMap(WarehouseTrendRow::getWarehouseId, r -> r, (a, b) -> a));
        assertEquals(0, new BigDecimal("50").compareTo(report.get(0L).getEndValue()), "未指定仓取当日值");
        assertEquals(0, BigDecimal.ZERO.compareTo(report.get(W1).getEndValue()),
                "分布未知日真实仓必须归 0，否则 carry 会与未指定仓重复计数");
        assertEquals(0, new BigDecimal("50").compareTo(resp.getTotalEndValue()),
                "期末合计必须等于物料级合计，不能双计");
    }

    // ---------------- T9 / T10 / T11 / T12 ----------------

    @Test
    @DisplayName("T9 仓筛选：传单仓只回该仓")
    void reportFiltersByWarehouse() {
        putStock(MATERIAL, W1, "10", "5");
        putStock(MATERIAL, W2, "20", "3");
        LocalDate date = LocalDate.of(2026, 12, 10);
        dailyService.capture(date, MATERIAL);

        Map<Long, WarehouseTrendRow> report = reportRows(date, date, List.of(W1));
        assertEquals(1, report.size());
        assertNotNull(report.get(W1));
        assertNull(report.get(W2));
    }

    @Test
    @DisplayName("T10 平均库存 = Σ日终 ÷ 天数")
    void averageValueIsDailyMean() {
        putStock(MATERIAL, W1, "10", "5");
        LocalDate d1 = LocalDate.of(2026, 12, 10);
        LocalDate d2 = LocalDate.of(2026, 12, 11);
        LocalDate d3 = LocalDate.of(2026, 12, 12);
        dailyService.capture(d1, MATERIAL);
        setQty(MATERIAL, W1, "20");
        dailyService.capture(d2, MATERIAL);
        setQty(MATERIAL, W1, "30");
        dailyService.capture(d3, MATERIAL);

        WarehouseTrendRow row = reportRows(d1, d3, null).get(W1);
        assertNotNull(row);
        // 日终金额 50 / 100 / 150，平均 100
        assertEquals(0, new BigDecimal("100.0000").compareTo(row.getAvgValue()));
        assertEquals(0, new BigDecimal("150").compareTo(row.getEndValue()));
    }

    @Test
    @DisplayName("T11 周转天数：无销货成本给 null，有则按公式")
    void turnoverDaysBoundary() {
        putStock(MATERIAL, W1, "10", "10");
        LocalDate d1 = LocalDate.of(2026, 12, 10);
        LocalDate d2 = LocalDate.of(2026, 12, 11);
        dailyService.capture(d1, MATERIAL);
        dailyService.capture(d2, MATERIAL);
        assertNull(reportRows(d1, d2, null).get(W1).getTurnoverDays(), "没有销货成本时不得给 0");

        addTx(MATERIAL, W1, "SALE_OUT", "-2", "-20", null, LocalDateTime.of(2026, 12, 11, 10, 0));
        WarehouseTrendRow row = reportRows(d1, d2, null).get(W1);
        // 平均库存 100、销货成本 20、2 天 → 周转次数 0.2 次 → 周转天数 2 ÷ 0.2 = 10 天
        assertEquals(0, new BigDecimal("10.0").compareTo(row.getTurnoverDays()));
    }

    @Test
    @DisplayName("T12 销货成本按流水仓库归仓，不跨仓分摊")
    void saleCostAttributedPerWarehouse() {
        putStock(MATERIAL, W1, "10", "10");
        putStock(MATERIAL, W2, "10", "10");
        LocalDate d1 = LocalDate.of(2026, 12, 10);
        LocalDate d2 = LocalDate.of(2026, 12, 11);
        dailyService.capture(d1, MATERIAL);
        dailyService.capture(d2, MATERIAL);
        addTx(MATERIAL, W1, "SALE_OUT", "-2", "-20", null, LocalDateTime.of(2026, 12, 11, 10, 0));
        addTx(MATERIAL, W2, "SALE_OUT", "-3", "-30", null, LocalDateTime.of(2026, 12, 11, 11, 0));

        Map<Long, WarehouseTrendRow> report = reportRows(d1, d2, null);
        assertEquals(0, new BigDecimal("20").compareTo(report.get(W1).getSaleCost()));
        assertEquals(0, new BigDecimal("30").compareTo(report.get(W2).getSaleCost()));
    }

    // ---------------- T13 ----------------

    @Test
    @DisplayName("T13 跨租户不可见")
    void crossTenantIsolation() {
        putStock(MATERIAL, W1, "10", "5");
        LocalDate date = LocalDate.of(2026, 12, 10);
        dailyService.capture(date, MATERIAL);

        TenantContext.setTenantId(2L);
        try {
            Map<Long, WarehouseTrendRow> other = reportRows(date, date, null);
            assertTrue(other.isEmpty(), "租户 2 不应看到租户 1 的快照");
        } finally {
            TenantContext.setTenantId(1L);
        }
    }
}
