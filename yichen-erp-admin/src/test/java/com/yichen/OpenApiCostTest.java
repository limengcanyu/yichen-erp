package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.framework.config.TenantContext;
import com.yichen.openapi.dto.InventoryCostView;
import com.yichen.openapi.dto.StockWriteRequest;
import com.yichen.openapi.dto.StockWriteResponse;
import com.yichen.openapi.service.OpenApiQueryService;
import com.yichen.openapi.service.OpenApiWriteService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M21-A 成本回读：出库/入库响应带成本 + 按业务单号批量读成本。
 *
 * 口径（见 docs/openapi-cost-readback-design.md）：
 *   - 出库成本取 Σ(批数量 × 批成本)，跨批时 unitCost 是加权均价；
 *   - 入库成本是实际落账价（显式 price → 原出库价 → 结存价 → 0）；
 *   - 幂等命中回放首次成本（成本是过账快照，不被后续期间变动污染）；
 *   - 读接口把「负数量正金额」统一成「正数量 + 正金额 + direction」。
 */
class OpenApiCostTest extends PostgresIntegrationTest {

    private static final Long MATERIAL = 880301L;
    private static final Long WAREHOUSE = 880302L;
    private static final String APP_KEY = "ak_cost_test";

    @Autowired private OpenApiWriteService writeService;
    @Autowired private OpenApiQueryService queryService;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("DELETE FROM sys_open_idempotency WHERE app_key = ?", APP_KEY);
        jdbc.update("DELETE FROM inv_transaction WHERE material_id = ?", MATERIAL);
        jdbc.update("DELETE FROM inv_stock WHERE material_id = ?", MATERIAL);
        jdbc.update("DELETE FROM inv_stock_daily WHERE material_id = ?", MATERIAL);
        if (materialMapper.selectById(MATERIAL) == null) {
            BaseMaterial material = new BaseMaterial();
            material.setId(MATERIAL);
            material.setCode("OA-COST-MAT");
            material.setName("成本回读测试物料");
            material.setUnit("PCS");
            material.setStatus("ENABLED");
            material.setDeleted(false);
            materialMapper.insert(material);
        }
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse warehouse = new BaseWarehouse();
            warehouse.setId(WAREHOUSE);
            warehouse.setCode("OA-COST-WH");
            warehouse.setName("成本回读测试仓");
            warehouse.setStatus("ENABLED");
            warehouse.setDeleted(false);
            warehouseMapper.insert(warehouse);
        }
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("出库响应带成本：跨批按 Σ(批数量×批成本)，unitCost 是加权均价")
    void crossBatchIssueReturnsWeightedCost() {
        // B1 5@10（先建账）、B2 5@20
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND, request("C-IN-1", "5", "10", "B1", null), "h-in-1");
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND, request("C-IN-2", "5", "20", "B2", null), "h-in-2");

        // 出 8 件不指定批次 → FIFO 先吃 B1 的 5 件再吃 B2 的 3 件
        StockWriteResponse out = writeService.write(APP_KEY, OpenApiWriteService.API_OUTBOUND,
                request("C-OUT-1", "8", null, null, "MB-COST-0001"), "h-out-1");

        assertEquals(0, new BigDecimal("110").compareTo(out.getCostAmount()),
                "5×10 + 3×20 = 110");
        assertEquals(0, new BigDecimal("13.75").compareTo(out.getUnitCost()),
                "加权均价 110/8 = 13.75，不是某一批的单价");
        assertEquals(0, new BigDecimal("8").compareTo(out.getQuantity()), "出库数量对外是正数");
    }

    @Test
    @DisplayName("入库响应带落账价：不传价时按结存成本落账，响应与台账一致")
    void inboundReturnsLandedPrice() {
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND, request("P-IN-1", "10", "12", "PB1", null), "h-p-1");

        // 不传价：沿用该批次结存成本 12
        StockWriteResponse second = writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND,
                request("P-IN-2", "5", null, "PB1", null), "h-p-2");

        BigDecimal stockCost = jdbc.queryForObject(
                "SELECT cost_price FROM inv_stock WHERE material_id = ? AND warehouse_id = ? AND batch_no = ?",
                BigDecimal.class, MATERIAL, WAREHOUSE, "PB1");
        assertEquals(0, stockCost.compareTo(second.getUnitCost()), "响应单价必须等于台账结存成本");
        assertEquals(0, new BigDecimal("60").compareTo(second.getCostAmount()), "5×12 = 60");
    }

    @Test
    @DisplayName("幂等命中回放首次成本：期间成本变了也不改历史金额")
    void idempotentReplayKeepsCost() {
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND, request("I-IN-1", "10", "10", "IB1", null), "h-i-1");
        StockWriteRequest outReq = request("I-OUT-1", "2", null, "IB1", "MB-COST-0002");
        StockWriteResponse first = writeService.write(APP_KEY, OpenApiWriteService.API_OUTBOUND, outReq, "h-i-out");

        // 把结存成本抬高，再重放同一个幂等键
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND, request("I-IN-2", "10", "30", "IB1", null), "h-i-2");
        StockWriteResponse replay = writeService.write(APP_KEY, OpenApiWriteService.API_OUTBOUND,
                request("I-OUT-1", "2", null, "IB1", "MB-COST-0002"), "h-i-out");

        assertTrue(replay.isIdempotent(), "同键同内容应判定幂等命中");
        assertEquals(0, first.getCostAmount().compareTo(replay.getCostAmount()),
                "回放的必须是首次过账时的成本（20），不能按抬价后的 30 重算");
        assertEquals(0, first.getUnitCost().compareTo(replay.getUnitCost()));
    }

    @Test
    @DisplayName("按单号批量读成本：一单多行全返回，不存在的单号不补空行，超 50 个报错")
    void costsByBizNos() {
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND, request("Q-IN-1", "10", "10", "QB1", null), "h-q-1");
        // 同一 externalNo 出两行（模拟一张领料单两行料）
        writeService.write(APP_KEY, OpenApiWriteService.API_OUTBOUND,
                request("Q-OUT-1", "3", null, "QB1", "MB-COST-1001"), "h-q-2");
        writeService.write(APP_KEY, OpenApiWriteService.API_OUTBOUND,
                request("Q-OUT-2", "2", null, "QB1", "MB-COST-1001"), "h-q-3");

        List<InventoryCostView> rows = queryService.transactionCosts(
                List.of("MB-COST-1001", "MB-NOT-EXIST"));
        assertEquals(2, rows.size(), "只返回真实存在的流水行，缺失单号不补空行");
        for (InventoryCostView row : rows) {
            assertEquals("MB-COST-1001", row.getBizNo());
            assertEquals("OUT", row.getDirection());
            assertTrue(row.getQuantity().signum() > 0, "数量统一成正数");
            assertTrue(row.getCostAmount().signum() > 0, "金额统一成正数");
            assertEquals(0, new BigDecimal("10").compareTo(row.getUnitCost()), "出库单价 10");
        }
        assertEquals(0, new BigDecimal("5").compareTo(
                rows.stream().map(InventoryCostView::getQuantity).reduce(BigDecimal.ZERO, BigDecimal::add)));

        List<String> tooMany = new ArrayList<>();
        for (int i = 0; i < 51; i++) {
            tooMany.add("MB-BULK-" + i);
        }
        BusinessException ex = assertThrows(BusinessException.class, () -> queryService.transactionCosts(tooMany));
        assertEquals(10001, ex.getCode(), "超过 50 个直接拒绝，避免「以为查全了其实只查了前 50」");
    }

    // ---------------------------------------------------------------- 辅助

    private StockWriteRequest request(String idemKey, String qty, String price, String batchNo, String externalNo) {
        StockWriteRequest request = new StockWriteRequest();
        request.setIdempotencyKey(idemKey);
        request.setMaterialId(MATERIAL);
        request.setWarehouseId(WAREHOUSE);
        request.setQuantity(new BigDecimal(qty));
        request.setPrice(price == null ? null : new BigDecimal(price));
        request.setBatchNo(batchNo);
        request.setExternalNo(externalNo);
        return request;
    }
}
