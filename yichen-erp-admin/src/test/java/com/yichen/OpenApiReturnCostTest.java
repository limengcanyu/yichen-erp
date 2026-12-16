package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.entity.InvStock;
import com.yichen.inventory.service.InventoryService;
import com.yichen.openapi.dto.StockWriteRequest;
import com.yichen.openapi.service.OpenApiWriteService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 退料/红冲按原发料成本回冲：结存成本在发料与退料之间变过，也不能把价差灌进存货金额。
 * 口径：price 显式传入 > 原出库单单价 > 现结存成本 > 0。
 */
@SpringBootTest
@ActiveProfiles("test")
class OpenApiReturnCostTest {

    private static final Long MATERIAL = 880201L;
    private static final Long WAREHOUSE = 880202L;
    private static final String APP_KEY = "ak_return_cost_test";

    @Autowired private OpenApiWriteService writeService;
    @Autowired private InventoryService inventoryService;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;
    @Autowired private JdbcTemplate jdbc;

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
            material.setCode("OA-RET-MAT");
            material.setName("退料成本测试物料");
            material.setUnit("PCS");
            material.setStatus("ENABLED");
            material.setDeleted(false);
            materialMapper.insert(material);
        }
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse warehouse = new BaseWarehouse();
            warehouse.setId(WAREHOUSE);
            warehouse.setCode("OA-RET-WH");
            warehouse.setName("退料成本测试仓");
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
    @DisplayName("退料带原出库单号：按原发料价 10 入账，不按现结存 30")
    void returnUsesOriginalIssueCost() {
        // 10@10 建账 → 全出 → 再 10@30 入库，把结存成本抬到 30
        issueAllThenRaiseCost();

        StockWriteRequest ret = request("RET-COST-1", "5", null);
        ret.setSourceBizNo("MR-SRC-001");
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND, ret, "hash-ret-1");

        BigDecimal costAmount = jdbc.queryForObject(
                "SELECT cost_amount FROM inv_transaction WHERE material_id = ? AND quantity > 0 "
                        + "ORDER BY id DESC LIMIT 1", BigDecimal.class, MATERIAL);
        assertEquals(0, new BigDecimal("50.0000").compareTo(costAmount),
                "5 件必须按原价 10 入账（50），而不是按现结存 30（150）");
        // (10×30 + 5×10) / 15 = 23.3333
        InvStock stock = inventoryService.getStock(MATERIAL, WAREHOUSE);
        assertEquals(0, new BigDecimal("15").compareTo(stock.getQuantity()));
        assertEquals(0, new BigDecimal("23.3333").compareTo(stock.getCostPrice()));
    }

    @Test
    @DisplayName("原单号查不到出库流水：回落现结存成本，不报错")
    void unknownSourceFallsBackToCurrentCost() {
        issueAllThenRaiseCost();

        StockWriteRequest ret = request("RET-COST-2", "5", null);
        ret.setSourceBizNo("MR-NOT-EXIST");
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND, ret, "hash-ret-2");

        InvStock stock = inventoryService.getStock(MATERIAL, WAREHOUSE);
        assertEquals(0, new BigDecimal("30").compareTo(stock.getCostPrice()),
                "查不到原价时沿用结存 30 → (10×30+5×30)/15 = 30");
        assertEquals(0, new BigDecimal("15").compareTo(stock.getQuantity()));
    }

    @Test
    @DisplayName("显式传价优先级最高：原出库单号存在也以传入价为准")
    void explicitPriceWinsOverSource() {
        issueAllThenRaiseCost();

        StockWriteRequest ret = request("RET-COST-3", "5", new BigDecimal("12"));
        ret.setSourceBizNo("MR-SRC-001");
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND, ret, "hash-ret-3");

        BigDecimal costAmount = jdbc.queryForObject(
                "SELECT cost_amount FROM inv_transaction WHERE material_id = ? AND quantity > 0 "
                        + "ORDER BY id DESC LIMIT 1", BigDecimal.class, MATERIAL);
        assertEquals(0, new BigDecimal("60.0000").compareTo(costAmount), "5×12 = 60");
    }

    @Test
    @DisplayName("原出库单价可还原：多行同单号取最近一行，且不受退料自身入库行干扰")
    void unitCostIgnoresInboundRows() {
        issueAllThenRaiseCost();
        StockWriteRequest ret = request("RET-COST-4", "2", null);
        ret.setSourceBizNo("MR-SRC-001");
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND, ret, "hash-ret-4");

        BigDecimal unit = inventoryService.findOutboundUnitCost("MR-SRC-001", MATERIAL, WAREHOUSE);
        assertNotNull(unit);
        assertEquals(0, new BigDecimal("10").compareTo(unit), "只能取负数（出库）行的单价");
    }

    // ---------------------------------------------------------------- 辅助

    /** 10@10 建账、全部出库（biz_no=MR-SRC-001）、再 10@30 入库 */
    private void issueAllThenRaiseCost() {
        StockWriteRequest seed = request("SEED-IN-1", "10", new BigDecimal("10"));
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND, seed, "hash-seed-1");

        StockWriteRequest out = request("OUT-1", "10", null);
        out.setExternalNo("MR-SRC-001");
        writeService.write(APP_KEY, OpenApiWriteService.API_OUTBOUND, out, "hash-out-1");

        StockWriteRequest raise = request("RAISE-IN-1", "10", new BigDecimal("30"));
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND, raise, "hash-raise-1");
    }

    private StockWriteRequest request(String idemKey, String qty, BigDecimal price) {
        StockWriteRequest request = new StockWriteRequest();
        request.setIdempotencyKey(idemKey);
        request.setMaterialId(MATERIAL);
        request.setWarehouseId(WAREHOUSE);
        request.setQuantity(new BigDecimal(qty));
        request.setPrice(price);
        request.setExternalNo("MR-TEST-002");
        return request;
    }
}
