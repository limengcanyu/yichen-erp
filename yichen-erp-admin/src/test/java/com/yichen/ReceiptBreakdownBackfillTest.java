package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.dto.QualityTag;
import com.yichen.inventory.service.InvCostAdjustService;
import com.yichen.inventory.service.InventoryService;
import com.yichen.openapi.dto.StockWriteRequest;
import com.yichen.openapi.service.OpenApiWriteService;
import com.yichen.report.dto.ProductionCostSummaryView;
import com.yichen.report.service.ProductionCostSummaryService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M91 完工入库成本分项的回填与分批分摊（见 {@code docs/receipt-breakdown-backfill-design.md}）。
 *
 * <p>背景：MES 完工时材料成本常还没回读，先按默认价暂估入库（无分项），回读后再调重估把
 * 金额改对。分项此前只落在 {@code inv_cost_adjust}（重估单），{@code inv_transaction} 的
 * 三列一直是 NULL —— 报表 {@code unsplit_count} 按「三列全 NULL」统计，于是完工永远显示「未拆」
 * （真机 65 笔 / 4,606.9174）。
 *
 * <p>锁死的口径：
 * <ul>
 *   <li>重估带分项时回填到完工入库流水行（T1/T2/T3），分批按数量分摊、末批吞尾差（T4/T5）；</li>
 *   <li>已经是期望值的行不重复写（T6），整额错写的行被纠正（T7）；</li>
 *   <li>不带分项的重估/差异结转不动分项（T8/T9），重复重估幂等（T10）；</li>
 *   <li>回填后报表不再计「未拆」（T11），分项与目标额不符只告警不抛错（T12）；</li>
 *   <li>入库单行仍是三列直写（T13），出库不写分项（T14）；V85 只修整额重复（T15/T16）。</li>
 * </ul>
 */
class ReceiptBreakdownBackfillTest extends PostgresIntegrationTest {

    private static final Long MATERIAL = 884001L;
    private static final Long WAREHOUSE = 884002L;
    private static final String APP_KEY = "ak_receipt_backfill_test";

    @Autowired private InvCostAdjustService costAdjustService;
    @Autowired private InventoryService inventoryService;
    @Autowired private OpenApiWriteService writeService;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;
    @Autowired private ProductionCostSummaryService summaryService;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("DELETE FROM sys_open_idempotency WHERE app_key = ?", APP_KEY);
        jdbc.update("DELETE FROM inv_transaction WHERE material_id = ?", MATERIAL);
        jdbc.update("DELETE FROM inv_stock WHERE material_id = ?", MATERIAL);
        jdbc.update("DELETE FROM inv_stock_daily WHERE material_id = ?", MATERIAL);
        jdbc.update("DELETE FROM inv_cost_adjust WHERE material_id = ?", MATERIAL);
        if (materialMapper.selectById(MATERIAL) == null) {
            BaseMaterial material = new BaseMaterial();
            material.setId(MATERIAL);
            material.setCode("RBF-MAT");
            material.setName("分项回填测试物料");
            material.setUnit("PCS");
            material.setStatus("ENABLED");
            material.setDeleted(false);
            materialMapper.insert(material);
        }
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse warehouse = new BaseWarehouse();
            warehouse.setId(WAREHOUSE);
            warehouse.setCode("RBF-WH");
            warehouse.setName("分项回填测试仓");
            warehouse.setStatus("ENABLED");
            warehouse.setDeleted(false);
            warehouseMapper.insert(warehouse);
        }
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ------------------------------------------------------------ T1–T3 三个入口都回填

    @Test
    @DisplayName("T1 工单级重估带分项：三列写进 MES_IN 流水，三项和 = 成本金额")
    void workOrderAdjustStampsBreakdown() {
        receive("WO-RBF-1", 8_841_001L, "10", "10");

        costAdjustService.adjustByWorkOrder("WO-RBF-1", new BigDecimal("100"),
                new BigDecimal("60"), new BigDecimal("30"), new BigDecimal("10"));

        Map<String, Object> row = onlyRow("WO-RBF-1");
        assertMoney("60", row.get("material_cost_amount"), "材料分项");
        assertMoney("30", row.get("labor_cost_amount"), "人工分项");
        assertMoney("10", row.get("overhead_cost_amount"), "制造费用分项");
        BigDecimal split = money(row.get("material_cost_amount"))
                .add(money(row.get("labor_cost_amount")))
                .add(money(row.get("overhead_cost_amount")));
        assertEquals(0, money(row.get("cost_amount")).compareTo(split), "三项和必须等于本行成本金额");
    }

    @Test
    @DisplayName("T2 单批入口 adjustByInbound 带分项：同样回填")
    void inboundAdjustStampsBreakdown() {
        receive("WO-RBF-2", 8_842_001L, "10", "10");
        Long transId = onlyId("WO-RBF-2");

        costAdjustService.adjustByInbound(transId, new BigDecimal("100"),
                new BigDecimal("60"), new BigDecimal("30"), new BigDecimal("10"), null);

        Map<String, Object> row = onlyRow("WO-RBF-2");
        assertMoney("60", row.get("material_cost_amount"), "材料分项");
        assertMoney("30", row.get("labor_cost_amount"), "人工分项");
        assertMoney("10", row.get("overhead_cost_amount"), "制造费用分项");
    }

    @Test
    @DisplayName("T3 已全部发完的批次（走 fullyRealized）也回填分项")
    void fullyRealizedStampsBreakdown() {
        receive("WO-RBF-3", 8_843_001L, "10", "10");
        // 把货全部出掉：在手 0，重估只能记「已实现差额」
        inventoryService.decrease(MATERIAL, WAREHOUSE, (String) null, new BigDecimal("10"),
                "MES_OUT", "MES_WORK_ORDER", 8_843_999L, "WO-RBF-3-ISSUE");

        costAdjustService.adjustByWorkOrder("WO-RBF-3", new BigDecimal("120"),
                new BigDecimal("70"), new BigDecimal("40"), new BigDecimal("10"));

        Map<String, Object> row = onlyRow("WO-RBF-3");
        assertMoney("70", row.get("material_cost_amount"), "货发完了，分项仍要留痕");
        // 已发完批次的差额不落台账（M22-B 口径），另写一条 COST_REALIZED 流水进 6401
        assertMoney("100", row.get("cost_amount"), "原入库流水金额不动，差额在独立流水里");
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM inv_transaction WHERE biz_no = ? AND trans_type = 'COST_REALIZED' "
                        + "AND deleted = FALSE", Integer.class, "WO-RBF-3"),
                "已实现差额必须单独成一条 COST_REALIZED 流水");
    }

    // ------------------------------------------------------------ T4–T5 分批分摊

    @Test
    @DisplayName("T4 两批入库按数量分摊：2 件 + 3 件、材料 20 → 8 / 12")
    void splitAcrossBatchesByQuantity() {
        receive("WO-RBF-4", 8_844_001L, "2", "10");
        receive("WO-RBF-4", 8_844_002L, "3", "10");

        costAdjustService.adjustByWorkOrder("WO-RBF-4", new BigDecimal("50"),
                new BigDecimal("20"), new BigDecimal("20"), new BigDecimal("10"));

        List<Map<String, Object>> rows = rows("WO-RBF-4");
        assertEquals(2, rows.size());
        assertMoney("8", rows.get(0).get("material_cost_amount"), "第 1 批材料 = 20 × 2/5");
        assertMoney("12", rows.get(1).get("material_cost_amount"), "第 2 批材料 = 20 × 3/5");
        assertMoney("8", rows.get(0).get("labor_cost_amount"), "第 1 批人工 = 20 × 2/5");
        assertMoney("12", rows.get(1).get("labor_cost_amount"), "第 2 批人工 = 20 × 3/5");
        assertMoney("4", rows.get(0).get("overhead_cost_amount"), "第 1 批费用 = 10 × 2/5");
        assertMoney("6", rows.get(1).get("overhead_cost_amount"), "第 2 批费用 = 10 × 3/5");
    }

    @Test
    @DisplayName("T5 三批均分尾差：材料 10 → 3.3333 / 3.3333 / 3.3334")
    void lastBatchAbsorbsRemainder() {
        receive("WO-RBF-5", 8_845_001L, "1", "10");
        receive("WO-RBF-5", 8_845_002L, "1", "10");
        receive("WO-RBF-5", 8_845_003L, "1", "10");

        costAdjustService.adjustByWorkOrder("WO-RBF-5", new BigDecimal("30"),
                new BigDecimal("10"), BigDecimal.ZERO, BigDecimal.ZERO);

        List<Map<String, Object>> rows = rows("WO-RBF-5");
        assertMoney("3.3333", rows.get(0).get("material_cost_amount"), "第 1 批");
        assertMoney("3.3333", rows.get(1).get("material_cost_amount"), "第 2 批");
        assertMoney("3.3334", rows.get(2).get("material_cost_amount"), "最后一批吞掉 0.0001 尾差");
        BigDecimal total = BigDecimal.ZERO;
        for (Map<String, Object> row : rows) {
            total = total.add(money(row.get("material_cost_amount")));
        }
        assertEquals(0, new BigDecimal("10").compareTo(total), "Σ 必须精确等于工单材料分项");
    }

    // ------------------------------------------------------------ T6–T7 跳过正确值、纠正错值

    @Test
    @DisplayName("T6 已经是期望值的行不重复写：updated_time 不变")
    void correctRowsAreNotRewritten() {
        receive("WO-RBF-6", 8_846_001L, "10", "10");
        costAdjustService.adjustByWorkOrder("WO-RBF-6", new BigDecimal("100"),
                new BigDecimal("60"), new BigDecimal("30"), new BigDecimal("10"));
        Object before = onlyRow("WO-RBF-6").get("updated_time");

        // 同一目标是走 SKIPPED 分支，这里换个目标再调一次：分项重算成新值
        costAdjustService.adjustByWorkOrder("WO-RBF-6", new BigDecimal("200"),
                new BigDecimal("120"), new BigDecimal("60"), new BigDecimal("20"));
        assertMoney("120", onlyRow("WO-RBF-6").get("material_cost_amount"), "新目标带新分项，应覆盖");

        // 再调一次同样的目标：差额 < 0.01 走 SKIPPED，分项不该被动
        Object stamped = onlyRow("WO-RBF-6").get("updated_time");
        costAdjustService.adjustByWorkOrder("WO-RBF-6", new BigDecimal("200"),
                new BigDecimal("120"), new BigDecimal("60"), new BigDecimal("20"));
        assertEquals(stamped, onlyRow("WO-RBF-6").get("updated_time"), "分项已正确，不该再写库");
        assertNotNull(before);
    }

    @Test
    @DisplayName("T7 整额重复写的行被纠正：两行各 200 → 各 100")
    void inflatedRowsAreCorrected() {
        receive("WO-RBF-7", 8_847_001L, "1", "100");
        receive("WO-RBF-7", 8_847_002L, "1", "100");
        // 造真机 WO202612240004 的形态：两行 material 都写了工单总额 200
        jdbc.update("UPDATE inv_transaction SET material_cost_amount = 200 WHERE biz_no = ?", "WO-RBF-7");

        costAdjustService.adjustByWorkOrder("WO-RBF-7", new BigDecimal("200"),
                new BigDecimal("200"), BigDecimal.ZERO, BigDecimal.ZERO);

        List<Map<String, Object>> rows = rows("WO-RBF-7");
        assertMoney("100", rows.get(0).get("material_cost_amount"), "第 1 批材料 = 200 × 100/200");
        assertMoney("100", rows.get(1).get("material_cost_amount"), "第 2 批材料 = 200 × 100/200");
    }

    // ------------------------------------------------------------ T8–T10 不动分项、幂等

    @Test
    @DisplayName("T8 不带分项的重估不动流水：三列仍为 NULL")
    void adjustWithoutBreakdownLeavesColumnsNull() {
        receive("WO-RBF-8", 8_848_001L, "10", "10");

        costAdjustService.adjustByWorkOrder("WO-RBF-8", new BigDecimal("120"));

        Map<String, Object> row = onlyRow("WO-RBF-8");
        assertNull(row.get("material_cost_amount"), "老 M22-B 调用不传分项，不能凭空造");
        assertNull(row.get("labor_cost_amount"));
        assertNull(row.get("overhead_cost_amount"));
        // adjustCost 不改原行金额，差额另写一条 COST_ADJ 流水（M22 起「原行不动、差额单列」）
        assertMoney("100", row.get("cost_amount"), "原入库流水金额不动");
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM inv_transaction WHERE biz_no = ? AND trans_type = 'COST_ADJ' "
                        + "AND deleted = FALSE", Integer.class, "WO-RBF-8"), "差额要有一条 COST_ADJ 流水");
    }

    @Test
    @DisplayName("T9 差异结转（adjustByInbound 传 null 分项）只改金额、不动分项")
    void varianceCloseKeepsBreakdown() {
        receive("WO-RBF-9", 8_849_001L, "10", "10");
        costAdjustService.adjustByWorkOrder("WO-RBF-9", new BigDecimal("100"),
                new BigDecimal("60"), new BigDecimal("30"), new BigDecimal("10"));
        Long transId = onlyId("WO-RBF-9");

        costAdjustService.adjustByInbound(transId, new BigDecimal("130"), null, null, null, null);

        Map<String, Object> row = onlyRow("WO-RBF-9");
        assertMoney("60", row.get("material_cost_amount"), "差异结转不改成本构成");
        assertMoney("30", row.get("labor_cost_amount"));
        assertMoney("10", row.get("overhead_cost_amount"));
        // 差异结转同样只写差额流水、不动原行金额：这里是「三项和（100）仍是原成本」，
        // 而台账实际成本已经 130—— 这正是「三项和 = cost_amount」不能当不变量的真机形态
        assertMoney("100", row.get("cost_amount"), "原行金额不动");
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM inv_transaction WHERE biz_no = ? AND trans_type = 'COST_ADJ' "
                        + "AND deleted = FALSE", Integer.class, "WO-RBF-9"), "差异结转另写 COST_ADJ 流水");
    }

    @Test
    @DisplayName("T10 重复重估幂等：同一目标调两次，分项不变")
    void repeatAdjustIsIdempotent() {
        receive("WO-RBF-10", 8_850_001L, "4", "10");
        costAdjustService.adjustByWorkOrder("WO-RBF-10", new BigDecimal("40"),
                new BigDecimal("20"), new BigDecimal("15"), new BigDecimal("5"));
        Map<String, Object> first = onlyRow("WO-RBF-10");

        costAdjustService.adjustByWorkOrder("WO-RBF-10", new BigDecimal("40"),
                new BigDecimal("20"), new BigDecimal("15"), new BigDecimal("5"));
        Map<String, Object> second = onlyRow("WO-RBF-10");

        assertEquals(money(first.get("material_cost_amount")), money(second.get("material_cost_amount")));
        assertEquals(money(first.get("labor_cost_amount")), money(second.get("labor_cost_amount")));
        assertEquals(money(first.get("overhead_cost_amount")), money(second.get("overhead_cost_amount")));
    }

    // ------------------------------------------------------------ T11–T12 报表口径与告警

    @Test
    @DisplayName("T11 回填后报表不再计「未拆」：receiptSplitAmount = 成本合计")
    void reportNoLongerCountsUnsplit() {
        receive("WO-RBF-11", 8_851_001L, "10", "10");
        costAdjustService.adjustByWorkOrder("WO-RBF-11", new BigDecimal("100"),
                new BigDecimal("60"), new BigDecimal("30"), new BigDecimal("10"));

        ProductionCostSummaryView view = summaryService.summary(YearMonth.now().toString());

        assertEquals(0, view.getPeriodFlow().getReceiptUnsplitCount(),
                "M91 回填后完工入库不再有「三列全 NULL」的行");
        assertTrue(view.getPeriodFlow().getReceiptSplitAmount().compareTo(BigDecimal.ZERO) > 0,
                "拆行金额必须大于 0，否则凭证仍按整额贷 5001");
    }

    @Test
    @DisplayName("T12 分项合计与目标成本差 0.02：只告警不抛错")
    void mismatchOnlyWarns() {
        receive("WO-RBF-12", 8_852_001L, "10", "10");

        assertDoesNotThrow(() -> costAdjustService.adjustByWorkOrder("WO-RBF-12",
                new BigDecimal("100"), new BigDecimal("60"), new BigDecimal("30"), new BigDecimal("10.02")),
                "分项对不上是 MES 侧的问题，不能把已经改对的金额打回");
        assertMoney("60", onlyRow("WO-RBF-12").get("material_cost_amount"), "分项照写");
    }

    // ------------------------------------------------------------ T13–T14 开放接口侧

    @Test
    @DisplayName("T13 入库单行带分项：三列直写，四项和 = 成本金额")
    void inboundSingleLineStampsDirectly() {
        StockWriteRequest req = stockRequest("RBF-IN-13", "10", "10");
        req.setMaterialCostAmount(new BigDecimal("60"));
        req.setLaborCostAmount(new BigDecimal("30"));
        req.setOverheadCostAmount(new BigDecimal("10"));
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND, req, "h-rbf-in-13");

        Map<String, Object> row = onlyRowByBizId("RBF-IN-13");
        assertMoney("60", row.get("material_cost_amount"), "单行时就是全额，不分摊");
        assertMoney("30", row.get("labor_cost_amount"));
        assertMoney("10", row.get("overhead_cost_amount"));
    }

    @Test
    @DisplayName("T14 出库不写分项：MES_OUT 三列仍为 NULL")
    void outboundNeverStampsBreakdown() {
        StockWriteRequest inbound = stockRequest("RBF-SEED-14", "10", "10");
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND, inbound, "h-rbf-seed-14");
        StockWriteRequest outbound = stockRequest("RBF-OUT-14", "2", null);
        writeService.write(APP_KEY, OpenApiWriteService.API_OUTBOUND, outbound, "h-rbf-out-14");

        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT material_cost_amount, labor_cost_amount, overhead_cost_amount FROM inv_transaction "
                        + "WHERE material_id = ? AND trans_type = 'MES_OUT' AND deleted = FALSE", MATERIAL);
        assertEquals(1, rows.size());
        assertNull(rows.get(0).get("material_cost_amount"), "领料出库没有分项概念");
        assertNull(rows.get(0).get("labor_cost_amount"));
        assertNull(rows.get(0).get("overhead_cost_amount"));
    }

    // ------------------------------------------------------------ T15–T16 V85 迁移

    @Test
    @DisplayName("T15 V85 修整额重复：两行 material 各 200、cost 各 100 → 各 100")
    void migrationFixesInflatedRows() {
        // 真机形态：同一 MES 单据（同 biz_id）逐件入库两行，分项被整额刷了两遍
        receive("WO-RBF-15", 8_855_001L, "1", "100");
        receive("WO-RBF-15", 8_855_001L, "1", "100");
        jdbc.update("UPDATE inv_transaction SET material_cost_amount = 200 WHERE biz_no = ?", "WO-RBF-15");

        runV85();

        List<Map<String, Object>> rows = rows("WO-RBF-15");
        assertMoney("100", rows.get(0).get("material_cost_amount"), "按 cost 比例归一");
        assertMoney("100", rows.get(1).get("material_cost_amount"));
    }

    @Test
    @DisplayName("T16 V85 不动「和不符但不是重复」的行：material 6 / cost 10 保持原样")
    void migrationKeepsNonRepeatedRows() {
        receive("WO-RBF-16", 8_856_001L, "10", "10");
        // 单行，分项 6 ≠ cost 10：这是差异结转动过金额的合法形态，迁移不能按比例摊
        jdbc.update("UPDATE inv_transaction SET material_cost_amount = 6 WHERE biz_no = ?", "WO-RBF-16");

        runV85();

        assertMoney("6", onlyRow("WO-RBF-16").get("material_cost_amount"), "不动看起来「不平」的合法行");
    }

    // ------------------------------------------------------------ helpers

    private void receive(String workOrder, Long bizId, String qty, String price) {
        inventoryService.increase(MATERIAL, WAREHOUSE, (String) null, new BigDecimal(qty),
                new BigDecimal(price), "MES_IN", "MES_WORK_ORDER", bizId, workOrder,
                (QualityTag) null, (String) null);
    }

    private StockWriteRequest stockRequest(String idemKey, String qty, String price) {
        StockWriteRequest request = new StockWriteRequest();
        request.setIdempotencyKey(idemKey);
        request.setMaterialId(MATERIAL);
        request.setWarehouseId(WAREHOUSE);
        request.setQuantity(new BigDecimal(qty));
        request.setPrice(price == null ? null : new BigDecimal(price));
        request.setExternalNo(idemKey);
        return request;
    }

    private List<Map<String, Object>> rows(String workOrder) {
        return jdbc.queryForList(
                "SELECT id, cost_amount, material_cost_amount, labor_cost_amount, overhead_cost_amount, updated_time "
                        + "FROM inv_transaction WHERE biz_no = ? AND trans_type = 'MES_IN' AND deleted = FALSE "
                        + "ORDER BY id", workOrder);
    }

    private Map<String, Object> onlyRow(String workOrder) {
        List<Map<String, Object>> rows = rows(workOrder);
        assertEquals(1, rows.size(), workOrder + " 应恰好一条完工入库流水");
        return rows.get(0);
    }

    private Map<String, Object> onlyRowByBizId(String externalNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT material_cost_amount, labor_cost_amount, overhead_cost_amount "
                        + "FROM inv_transaction WHERE biz_no = ? AND trans_type = 'MES_IN' "
                        + "AND deleted = FALSE ORDER BY id", externalNo);
        assertEquals(1, rows.size(), externalNo + " 应恰好一条入库流水");
        return rows.get(0);
    }

    private Long onlyId(String workOrder) {
        return ((Number) onlyRow(workOrder).get("id")).longValue();
    }

    private BigDecimal money(Object value) {
        return value == null ? BigDecimal.ZERO : new BigDecimal(value.toString());
    }

    private void assertMoney(String expected, Object actual) {
        assertMoney(expected, actual, "");
    }

    private void assertMoney(String expected, Object actual, String message) {
        assertNotNull(actual, message + "（实际为 NULL）");
        assertEquals(0, new BigDecimal(expected).compareTo(new BigDecimal(actual.toString())),
                message + "：期望 " + expected + "，实际 " + actual);
    }

    /**
     * 直接重放 V85：迁移只在启动时跑一次，测试里要按当前造数重跑。
     *
     * <p>用 {@code jdbc.execute} 整段执行（PostgreSQL 的 simple query 支持多语句，
     * DO 块由服务端解析），不能用 {@code ScriptUtils}——它按分号切分，会把 {@code DO $$} 切碎。
     */
    private void runV85() {
        String sql;
        try {
            sql = new org.springframework.core.io.ClassPathResource(
                    "db/migration/V85__receipt_breakdown_backfill.sql")
                    .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("读不到 V85 迁移脚本", e);
        }
        jdbc.execute(sql);
    }
}
