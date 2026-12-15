package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.entity.InvStock;
import com.yichen.inventory.service.InventoryService;
import com.yichen.openapi.dto.StockWriteRequest;
import com.yichen.openapi.dto.StockWriteResponse;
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
 * 开放平台入库价格语义：MES 领料红冲只推数量、不知道 ERP 成本。
 * 未传 price 必须沿用该物料在该仓库的当前结存成本，否则按 0 入账会把移动加权成本直接稀释。
 */
@SpringBootTest
@ActiveProfiles("test")
class OpenApiInboundPriceTest {

    private static final Long MATERIAL = 880101L;
    private static final Long WAREHOUSE = 880102L;
    private static final String APP_KEY = "ak_price_test";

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
            material.setCode("OA-PRICE-MAT");
            material.setName("开放接口价格测试物料");
            material.setUnit("PCS");
            material.setStatus("ENABLED");
            material.setDeleted(false);
            materialMapper.insert(material);
        }
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse warehouse = new BaseWarehouse();
            warehouse.setId(WAREHOUSE);
            warehouse.setCode("OA-PRICE-WH");
            warehouse.setName("开放接口价格测试仓");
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
    @DisplayName("无台账且未传价格：按 0 建账，不抛空指针")
    void inboundWithoutPriceOnEmptyStock() {
        StockWriteResponse response = writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND,
                request("PRICE-EMPTY-1", "10", null), "hash-empty-1");

        assertEquals(0, new BigDecimal("10").compareTo(response.getBalanceQty()));
        InvStock stock = inventoryService.getStock(MATERIAL, WAREHOUSE);
        assertNotNull(stock, "应建出台账");
        assertEquals(0, BigDecimal.ZERO.compareTo(stock.getCostPrice()), "无历史成本时按 0 建账");
    }

    @Test
    @DisplayName("未传价格：沿用当前结存成本，移动加权成本不被稀释")
    void inboundWithoutPriceKeepsCost() {
        inventoryService.increase(MATERIAL, WAREHOUSE, new BigDecimal("10"), new BigDecimal("15"),
                "TEST_IN", "TEST", 1L, "SEED-1");

        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND,
                request("PRICE-KEEP-1", "10", null), "hash-keep-1");

        InvStock stock = inventoryService.getStock(MATERIAL, WAREHOUSE);
        assertEquals(0, new BigDecimal("20").compareTo(stock.getQuantity()));
        assertEquals(0, new BigDecimal("15").compareTo(stock.getCostPrice()),
                "未传价入库后成本仍是 15，不能掉到 7.5");
    }

    @Test
    @DisplayName("显式传价格：仍按传入价参与移动加权")
    void inboundWithExplicitPriceUsesIt() {
        inventoryService.increase(MATERIAL, WAREHOUSE, new BigDecimal("10"), new BigDecimal("15"),
                "TEST_IN", "TEST", 1L, "SEED-2");

        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND,
                request("PRICE-SET-1", "10", new BigDecimal("30")), "hash-set-1");

        InvStock stock = inventoryService.getStock(MATERIAL, WAREHOUSE);
        assertEquals(0, new BigDecimal("22.5").compareTo(stock.getCostPrice()), "显式价格必须生效");
    }

    @Test
    @DisplayName("同幂等键重放：返回幂等标记且库存不再变动")
    void replayIsIdempotent() {
        StockWriteRequest request = request("PRICE-IDEM-1", "10", null);
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND, request, "hash-idem-1");

        StockWriteResponse replay = writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND,
                request, "hash-idem-1");

        assertTrue(replay.isIdempotent());
        assertEquals(0, new BigDecimal("10").compareTo(
                inventoryService.getStock(MATERIAL, WAREHOUSE).getQuantity()));
    }

    private StockWriteRequest request(String idemKey, String qty, BigDecimal price) {
        StockWriteRequest request = new StockWriteRequest();
        request.setIdempotencyKey(idemKey);
        request.setMaterialId(MATERIAL);
        request.setWarehouseId(WAREHOUSE);
        request.setQuantity(new BigDecimal(qty));
        request.setPrice(price);
        request.setExternalNo("MR-TEST-001");
        return request;
    }
}
