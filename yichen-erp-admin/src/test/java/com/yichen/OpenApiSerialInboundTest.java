package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.entity.InvStock;
import com.yichen.inventory.service.InventoryService;
import com.yichen.openapi.dto.StockWriteRequest;
import com.yichen.openapi.service.OpenApiWriteService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M66 另一半：MES 完工入库把序列号透传到开放接口后，ERP 必须按号建「qty=1 的批次桶」并建序列号档案。
 *
 * <p>MES 侧只做采集与留痕（见 MES 仓 {@code docs/serial-production-design.md}），
 * 序列号的权威在 ERP：件在哪、卖没卖，全部由 {@code inv_stock} + {@code inv_transaction} 派生。
 */
class OpenApiSerialInboundTest extends PostgresIntegrationTest {

    private static final Long SERIAL_MAT = 880401L;
    private static final Long NONE_MAT = 880402L;
    private static final Long WAREHOUSE = 880403L;
    private static final String APP_KEY = "ak_serial_inbound_test";

    @Autowired private OpenApiWriteService writeService;
    @Autowired private InventoryService inventoryService;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("DELETE FROM sys_open_idempotency WHERE app_key = ?", APP_KEY);
        for (Long mat : List.of(SERIAL_MAT, NONE_MAT)) {
            jdbc.update("DELETE FROM base_serial WHERE material_id = ?", mat);
            jdbc.update("DELETE FROM inv_transaction WHERE material_id = ?", mat);
            jdbc.update("DELETE FROM inv_stock WHERE material_id = ?", mat);
            jdbc.update("DELETE FROM inv_stock_daily WHERE material_id = ?", mat);
        }
        seedMaterial(SERIAL_MAT, "OA-SN-MAT", "MES 完工带号整机", "SERIAL");
        seedMaterial(NONE_MAT, "OA-SN-NONE", "MES 完工不带号物料", "NONE");
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse warehouse = new BaseWarehouse();
            warehouse.setId(WAREHOUSE);
            warehouse.setCode("OA-SN-WH");
            warehouse.setName("序列号开放入库测试仓");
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
    @DisplayName("SERIAL 物料完工 3 台带 3 个号：三桶各 1 件，档案来源 PRODUCTION、来源单号=MES 工单号")
    void inboundWithSerialNos() {
        StockWriteRequest request = request(SERIAL_MAT, new BigDecimal("3"), "SN-M1,SN-M2,SN-M3");

        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND, request, "hash-sn-1");

        for (String sn : List.of("SN-M1", "SN-M2", "SN-M3")) {
            InvStock stock = inventoryService.getStock(SERIAL_MAT, WAREHOUSE, sn);
            assertEquals(0, BigDecimal.ONE.compareTo(stock.getQuantity()), sn + " 必须是独立的一件桶");
        }
        // 序列号物料不允许整批落 DEFAULT（否则「按号管理」就成了摆设）
        assertNull(inventoryService.getStock(SERIAL_MAT, WAREHOUSE, InventoryService.BATCH_DEFAULT),
                "带号入库不能同时留下 DEFAULT 桶");

        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM base_serial WHERE material_id = ?", Integer.class, SERIAL_MAT);
        assertEquals(3, count);
        String sourceType = jdbc.queryForObject(
                "SELECT source_type FROM base_serial WHERE material_id = ? AND serial_no = 'SN-M1'",
                String.class, SERIAL_MAT);
        String sourceDocNo = jdbc.queryForObject(
                "SELECT source_doc_no FROM base_serial WHERE material_id = ? AND serial_no = 'SN-M1'",
                String.class, SERIAL_MAT);
        assertEquals("PRODUCTION", sourceType, "MES_IN 必须归到生产来源，追溯链才能接上车间");
        assertEquals("WO202612249001", sourceDocNo, "来源单号取调用方工单号，追溯页显示的就是它");
    }

    @Test
    @DisplayName("SERIAL 物料不给号：10001 拒绝，台账与档案都不动")
    void inboundWithoutSerialRejected() {
        StockWriteRequest request = request(SERIAL_MAT, new BigDecimal("3"), null);

        BusinessException e = assertThrows(BusinessException.class,
                () -> writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND, request, "hash-sn-2"));

        assertEquals(10001, e.getCode());
        assertNull(inventoryService.getStock(SERIAL_MAT, WAREHOUSE), "被拒不能建台账");
        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM base_serial WHERE material_id = ?", Integer.class, SERIAL_MAT));
    }

    @Test
    @DisplayName("NONE 物料带号：号被忽略、落默认桶、不建档案（不因多传一个字段就失败）")
    void nonSerialMaterialIgnoresNos() {
        StockWriteRequest request = request(NONE_MAT, new BigDecimal("3"), "SN-X1,SN-X2,SN-X3");

        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND, request, "hash-sn-3");

        InvStock stock = inventoryService.getStock(NONE_MAT, WAREHOUSE);
        assertEquals(0, new BigDecimal("3").compareTo(stock.getQuantity()));
        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM base_serial WHERE material_id = ?", Integer.class, NONE_MAT));
        assertTrue(true, "不抛异常即为放行");
    }

    // ---------------------------------------------------------------- 辅助

    private StockWriteRequest request(Long materialId, BigDecimal qty, String serialNos) {
        StockWriteRequest request = new StockWriteRequest();
        request.setIdempotencyKey("SN-IN-" + materialId);
        request.setMaterialId(materialId);
        request.setWarehouseId(WAREHOUSE);
        request.setQuantity(qty);
        request.setPrice(new BigDecimal("100"));
        request.setExternalNo("WO202612249001");
        request.setSerialNos(serialNos);
        return request;
    }

    private void seedMaterial(Long id, String code, String name, String tracking) {
        if (materialMapper.selectById(id) != null) {
            jdbc.update("UPDATE base_material SET tracking = ? WHERE id = ?", tracking, id);
            return;
        }
        BaseMaterial material = new BaseMaterial();
        material.setId(id);
        material.setCode(code);
        material.setName(name);
        material.setUnit("台");
        material.setStatus("ENABLED");
        material.setTracking(tracking);
        material.setDeleted(false);
        materialMapper.insert(material);
    }
}
