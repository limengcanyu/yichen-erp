package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.service.InvCostAdjustService;
import com.yichen.openapi.dto.StockWriteRequest;
import com.yichen.openapi.service.OpenApiWriteService;
import com.yichen.report.dto.WorkOrderBatch;
import com.yichen.report.dto.WorkOrderCostResponse;
import com.yichen.report.dto.WorkOrderCostRow;
import com.yichen.report.service.WorkOrderCostService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M59-A 工单成本表：料工费分项落库 + 按工单聚合 + 退料单列 + 重估计入实际成本。
 *
 * <p>口径见 docs/production-cost-accounting-design.md §3（D1–D3）与 §7。
 * 全部走真实链路造数：由开放平台写接口入库，分项落库逻辑才被测到；重估走 M22 的
 * {@code InvCostAdjustService}，报表读的是同一条流水链。
 */
class WorkOrderCostTest extends PostgresIntegrationTest {

    private static final String APP_KEY = "ak_wo_cost_test";
    private static final Long MATERIAL = 990101L;
    private static final Long RAW_MATERIAL = 990102L;
    private static final Long WAREHOUSE = 990103L;

    @Autowired private OpenApiWriteService writeService;
    @Autowired private WorkOrderCostService service;
    @Autowired private InvCostAdjustService costAdjustService;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        warehouse(WAREHOUSE, "WO-COST-WH", "工单成本测试仓");
        material(MATERIAL, "WO-COST-FG", "工单成本成品");
        material(RAW_MATERIAL, "WO-COST-RM", "工单成本原料");
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("分项落库：材料/人工/费用各自入库，报表四项之和等于入账金额")
    void componentsPersistedAndAggregated() {
        StockWriteRequest req = inbound("WO-COST-1", MATERIAL, "2", null, "WO-1");
        req.setMaterialCostAmount(new BigDecimal("3.2"));
        req.setLaborCostAmount(new BigDecimal("8"));
        req.setOverheadCostAmount(new BigDecimal("1.6"));
        req.setLaborMinutes(120);
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND, req, "h-1");

        // 分项真的落到了流水上，不是只写备注
        assertEquals(0, new BigDecimal("3.2").compareTo(column("material_cost_amount", "WO-1")), "材料分项");
        assertEquals(0, new BigDecimal("8").compareTo(column("labor_cost_amount", "WO-1")), "人工分项");
        assertEquals(0, new BigDecimal("1.6").compareTo(column("overhead_cost_amount", "WO-1")), "费用分项");
        assertEquals(120, jdbc.queryForObject(
                "SELECT labor_minutes FROM inv_transaction WHERE biz_no = 'WO-1' AND trans_type = 'MES_IN'",
                Integer.class));

        WorkOrderCostRow row = single("WO-1");
        assertEquals(0, new BigDecimal("2").compareTo(row.getQuantity()));
        assertEquals(0, new BigDecimal("3.2").compareTo(row.getMaterialCost()));
        assertEquals(0, new BigDecimal("8").compareTo(row.getLaborCost()));
        assertEquals(0, new BigDecimal("1.6").compareTo(row.getOverheadCost()));
        assertEquals(0, new BigDecimal("12.8").compareTo(row.getActualCost()), "实际成本 = 入账金额");
        assertEquals(0, new BigDecimal("6.4").compareTo(row.getUnitCost()), "单位成本 12.8 / 2");
        assertEquals(0, BigDecimal.ZERO.compareTo(row.getRoundingDiff()), "2 件不产生尾差");
        assertFalse(row.isComponentMissing());
        assertFalse(row.isAbnormal());
    }

    @Test
    @DisplayName("分批入库：同一工单两批各一行流水，报表聚合成一张工单，行展开能看到两批")
    void batchesAggregateToOneRow() {
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND,
                inbound("WO-COST-2a", MATERIAL, "2", "10", "WO-2"), "h-2a");
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND,
                inbound("WO-COST-2b", MATERIAL, "3", "12", "WO-2"), "h-2b");

        List<WorkOrderCostRow> rows = currentPeriodRows();
        assertEquals(1, rows.size(), "同一工单只出一行");
        WorkOrderCostRow row = rows.get(0);
        assertEquals(0, new BigDecimal("5").compareTo(row.getQuantity()), "数量 2 + 3");
        assertEquals(0, new BigDecimal("56").compareTo(row.getActualCost()), "金额 20 + 36");

        List<WorkOrderBatch> batches = service.batches("WO-2");
        assertEquals(2, batches.size(), "行展开按流水列出两批");
        assertEquals(0, new BigDecimal("10").compareTo(batches.get(0).getUnitCost()), "第一批 20/2");
        assertEquals(0, new BigDecimal("12").compareTo(batches.get(1).getUnitCost()), "第二批 36/3");
    }

    @Test
    @DisplayName("退料单列：source_biz_no 非空的入库不进完工金额，只记退料量与退料金额")
    void returnsListedSeparately() {
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND,
                inbound("WO-COST-3a", MATERIAL, "10", "5", "WO-3"), "h-3a");

        // 退料：入库回原料仓，带原领料单号（MES 的 MaterialReturnHandler 就是这么发的）
        StockWriteRequest back = inbound("WO-COST-3b", RAW_MATERIAL, "4", "2", "WO-3");
        back.setSourceBizNo("MI-ISSUE-0001");
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND, back, "h-3b");

        WorkOrderCostRow row = single("WO-3");
        assertEquals(0, new BigDecimal("10").compareTo(row.getQuantity()), "退料不冲减完工数量");
        assertEquals(0, new BigDecimal("50").compareTo(row.getActualCost()), "退料金额不进完工成本");
        assertEquals(0, new BigDecimal("4").compareTo(row.getReturnQty()), "退料量单列");
        assertEquals(0, new BigDecimal("8").compareTo(row.getReturnAmount()), "退料金额单列");
        assertEquals("MI-ISSUE-0001", jdbc.queryForObject(
                "SELECT source_biz_no FROM inv_transaction WHERE biz_no = 'WO-3' AND material_id = ?",
                String.class, RAW_MATERIAL), "退料来源单号要落库");
    }

    @Test
    @DisplayName("重估计入实际成本：MES 补报工时重估后，报表的调整额与实际成本同步变化")
    void revaluationCountsIntoActualCost() {
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND,
                inbound("WO-COST-4", MATERIAL, "2", "10", "WO-4"), "h-4");
        // 已入账 20（2 × 10），目标 27.2：差额 7.2 记一张 COST_ADJ
        costAdjustService.adjustByWorkOrder("WO-4", new BigDecimal("27.2"));

        WorkOrderCostRow row = single("WO-4");
        assertEquals(0, new BigDecimal("27.2").compareTo(row.getActualCost()), "入账 20 + 重估 7.2");
        assertEquals(0, new BigDecimal("7.2").compareTo(row.getAdjustAmount()));
        assertEquals(1, row.getAdjustCount());
        assertEquals(0, new BigDecimal("13.6").compareTo(row.getUnitCost()), "27.2 / 2");
    }

    @Test
    @DisplayName("没归集成本：料工费全 0 但有数量 → abnormal，且分项标记为「无」")
    void missingComponentsMarkedAbnormal() {
        StockWriteRequest req = inbound("WO-COST-5", MATERIAL, "4", "25", "WO-5");
        req.setMaterialCostAmount(null);
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND, req, "h-5");

        WorkOrderCostRow row = single("WO-5");
        assertTrue(row.isComponentMissing(), "没有分项要能识别出来，不能显示成 0");
        assertTrue(row.isAbnormal(), "有数量但料工费全 0 就是异常");
        assertEquals(0, new BigDecimal("100").compareTo(row.getActualCost()), "入账金额照常（暂估价）");
    }

    @Test
    @DisplayName("期间过滤按 trans_time：上月的入库不出现在本月表里")
    void periodFilterByTransTime() {
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND,
                inbound("WO-COST-6", MATERIAL, "1", "10", "WO-6"), "h-6");
        jdbc.update("UPDATE inv_transaction SET trans_time = ? WHERE biz_no = 'WO-6'",
                LocalDateTime.now().minusMonths(1));

        assertEquals(0, service.page(YearMonth.now().toString(), null, false, 1, 20).getTotal(),
                "本月不该有上月流水");
        assertEquals(1, service.page(YearMonth.now().minusMonths(1).toString(), null, false, 1, 20)
                .getTotal(), "上月能查到");
    }

    @Test
    @DisplayName("关键字匹配工单号与物料编码")
    void keywordMatchesWorkOrderAndMaterial() {
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND,
                inbound("WO-COST-7a", MATERIAL, "1", "10", "WO-ALPHA-1"), "h-7a");
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND,
                inbound("WO-COST-7b", MATERIAL, "1", "10", "WO-BETA-2"), "h-7b");

        assertEquals(1, service.page(null, "ALPHA", false, 1, 20).getTotal(), "按工单号");
        assertEquals(2, service.page(null, "WO-COST-FG", false, 1, 20).getTotal(), "按物料编码");
        assertEquals(0, service.page(null, "不存在的关键字", false, 1, 20).getTotal());
    }

    @Test
    @DisplayName("历史流水（V63 之前没有分项）不报错：金额取流水，分项显示为空")
    void legacyRowsWithoutComponents() {
        // 直接造一条 V63 之前的流水：只有 cost_amount，四个分项列全 NULL
        jdbc.update("""
                INSERT INTO inv_transaction (id, tenant_id, material_id, warehouse_id, trans_type,
                    biz_type, biz_id, biz_no, quantity, cost_amount, balance_qty, trans_time, deleted)
                VALUES (990199, 1, ?, ?, 'MES_IN', 'MES_WORK_ORDER', 990198, 'WO-LEGACY-1', 2, 30, 2, ?, FALSE)
                """, MATERIAL, WAREHOUSE, LocalDateTime.now());

        WorkOrderCostRow row = single("WO-LEGACY-1");
        assertTrue(row.isComponentMissing(), "老流水没有分项");
        assertEquals(0, new BigDecimal("30").compareTo(row.getActualCost()), "金额以流水为准");
        assertEquals(0, new BigDecimal("15").compareTo(row.getUnitCost()), "30 / 2");
        assertEquals(0, BigDecimal.ZERO.compareTo(row.getMaterialCost()), "分项按 0 返回，页面显示 -");
    }

    @Test
    @DisplayName("分批工单重估：差额按各批数量分摊，工单总额落到目标（旧实现只改最后一批，会翻成 56−36+40）")
    void multiBatchRevaluationSplitsByQuantity() {
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND,
                inbound("WO-COST-5a", MATERIAL, "2", "10", "WO-5"), "h-5a");
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND,
                inbound("WO-COST-5b", MATERIAL, "3", "12", "WO-5"), "h-5b");
        assertEquals(0, new BigDecimal("56").compareTo(single("WO-5").getActualCost()), "已入账 20 + 36");

        var outcome = costAdjustService.adjustByWorkOrder("WO-5", new BigDecimal("40"));
        assertEquals("ADJUSTED", outcome.getStatus());
        assertEquals(0, new BigDecimal("56").compareTo(outcome.getOldAmount()), "起点 = 各批入账金额之和");
        assertEquals(0, new BigDecimal("40").compareTo(outcome.getNewAmount()), "落到目标 40");
        assertEquals(0, new BigDecimal("5").compareTo(outcome.getQuantity()), "数量按工单合计");
        assertNotNull(outcome.getDocNos());
        assertEquals(2, outcome.getDocNos().split(",").length, "两批各一张调整单");

        WorkOrderCostRow row = single("WO-5");
        assertEquals(0, new BigDecimal("40").compareTo(row.getActualCost()), "工单实际成本 = 40，不是 60");
        assertEquals(0, new BigDecimal("8").compareTo(row.getUnitCost()), "40 / 5");
        assertEquals(0, new BigDecimal("-16").compareTo(row.getAdjustAmount()), "调整差额 −16");
        assertEquals(2, row.getAdjustCount(), "两张调整单都算进来");

        Integer adjRows = jdbc.queryForObject(
                "SELECT count(*) FROM inv_cost_adjust WHERE work_order_no = 'WO-5' AND status = 'ADJUSTED'",
                Integer.class);
        assertEquals(2, adjRows, "每批一张单据");
    }

    // ---------------------------------------------------------------- 辅助

    private StockWriteRequest inbound(String idemKey, Long materialId, String qty,
                                      String price, String workOrderNo) {
        StockWriteRequest request = new StockWriteRequest();
        request.setIdempotencyKey(idemKey);
        request.setMaterialId(materialId);
        request.setWarehouseId(WAREHOUSE);
        request.setQuantity(new BigDecimal(qty));
        request.setPrice(price == null ? null : new BigDecimal(price));
        request.setExternalNo(workOrderNo);
        return request;
    }

    private WorkOrderCostRow single(String workOrderNo) {
        List<WorkOrderCostRow> rows = currentPeriodRows();
        return rows.stream().filter(r -> workOrderNo.equals(r.getWorkOrderNo())).findFirst()
                .orElseThrow(() -> new AssertionError("报表里没有工单 " + workOrderNo
                        + "，实际：" + rows.stream().map(WorkOrderCostRow::getWorkOrderNo).toList()));
    }

    private List<WorkOrderCostRow> currentPeriodRows() {
        WorkOrderCostResponse response = service.page(YearMonth.now().toString(), null, false, 1, 50);
        assertNotNull(response.getRecords());
        return response.getRecords();
    }

    private BigDecimal column(String name, String workOrderNo) {
        return jdbc.queryForObject("SELECT " + name + " FROM inv_transaction "
                + "WHERE biz_no = ? AND trans_type = 'MES_IN' ORDER BY id DESC LIMIT 1",
                BigDecimal.class, workOrderNo);
    }

    private void material(Long id, String code, String name) {
        if (materialMapper.selectById(id) != null) {
            return;
        }
        BaseMaterial entity = new BaseMaterial();
        entity.setId(id);
        entity.setCode(code);
        entity.setName(name);
        entity.setUnit("PCS");
        entity.setStatus("ENABLED");
        entity.setDeleted(false);
        materialMapper.insert(entity);
    }

    private void warehouse(Long id, String code, String name) {
        if (warehouseMapper.selectById(id) != null) {
            return;
        }
        BaseWarehouse entity = new BaseWarehouse();
        entity.setId(id);
        entity.setCode(code);
        entity.setName(name);
        entity.setStatus("ENABLED");
        entity.setDeleted(false);
        warehouseMapper.insert(entity);
    }
}
