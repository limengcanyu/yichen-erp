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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 完工回写带质检状态：MES 完工入库把检验结论落到流水，ERP 靠它区分
 * 合格 / 让步接收 / 不合格 / 未检验。结论只做标记，不改变入库数量与成本。
 */
@SpringBootTest
@ActiveProfiles("test")
class OpenApiQualityTagTest {

    private static final Long MATERIAL = 880301L;
    private static final Long WAREHOUSE = 880302L;
    private static final String APP_KEY = "ak_quality_tag_test";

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
            material.setCode("OA-QLT-MAT");
            material.setName("质检状态测试物料");
            material.setUnit("PCS");
            material.setStatus("ENABLED");
            material.setDeleted(false);
            materialMapper.insert(material);
        }
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse warehouse = new BaseWarehouse();
            warehouse.setId(WAREHOUSE);
            warehouse.setCode("OA-QLT-WH");
            warehouse.setName("质检状态测试仓");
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
    @DisplayName("让步接收入库：流水落 quality_status 与检验单号，备注写中文结论，数量成本照常")
    void concessionInboundTagged() {
        StockWriteRequest request = request("QLT-1");
        request.setQualityStatus("CONCESSION");
        request.setInspectionNo("QI202612160001");
        request.setRemark("MES 工单完工入库，批次 B-QLT-1");

        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND, request, "hash-qlt-1");

        String status = jdbc.queryForObject(
                "SELECT quality_status FROM inv_transaction WHERE material_id = ? AND quantity > 0 "
                        + "ORDER BY id DESC LIMIT 1", String.class, MATERIAL);
        String inspectionNo = jdbc.queryForObject(
                "SELECT inspection_no FROM inv_transaction WHERE material_id = ? AND quantity > 0 "
                        + "ORDER BY id DESC LIMIT 1", String.class, MATERIAL);
        String remark = jdbc.queryForObject(
                "SELECT remark FROM sys_open_idempotency WHERE app_key = ? AND idem_key = ?",
                String.class, APP_KEY, "QLT-1");

        assertEquals("CONCESSION", status);
        assertEquals("QI202612160001", inspectionNo);
        assertNotNull(remark);
        assertEquals(true, remark.contains("让步接收"), "备注应写中文结论，实际：" + remark);
        assertEquals(true, remark.contains("QI202612160001"), "备注应带检验单号，实际：" + remark);

        // 结论不改变数量与成本：6 件 × 8 = 48
        InvStock stock = inventoryService.getStock(MATERIAL, WAREHOUSE);
        assertEquals(0, new BigDecimal("6").compareTo(stock.getQuantity()));
        assertEquals(0, new BigDecimal("8").compareTo(stock.getCostPrice()));
    }

    @Test
    @DisplayName("不传质量结论：两列留空，不影响入库")
    void withoutTagLeavesNull() {
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND, request("QLT-2"), "hash-qlt-2");

        String status = jdbc.queryForObject(
                "SELECT quality_status FROM inv_transaction WHERE material_id = ? AND quantity > 0 "
                        + "ORDER BY id DESC LIMIT 1", String.class, MATERIAL);
        assertNull(status, "未传结论时流水的 quality_status 应为空");
    }

    @Test
    @DisplayName("非法质量结论：报 10001，库存与流水都不变")
    void illegalStatusRejected() {
        StockWriteRequest request = request("QLT-3");
        request.setQualityStatus("GOOD");

        BusinessException e = assertThrows(BusinessException.class,
                () -> writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND, request, "hash-qlt-3"));

        assertEquals(10001, e.getCode(), "非法结论必须是参数错误");
        assertNull(inventoryService.getStock(MATERIAL, WAREHOUSE), "校验失败不能建台账");
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM inv_transaction WHERE material_id = ?", Integer.class, MATERIAL);
        assertEquals(0, count);
    }

    // ---------------------------------------------------------------- 辅助

    private StockWriteRequest request(String idemKey) {
        StockWriteRequest request = new StockWriteRequest();
        request.setIdempotencyKey(idemKey);
        request.setMaterialId(MATERIAL);
        request.setWarehouseId(WAREHOUSE);
        request.setQuantity(new BigDecimal("6"));
        request.setPrice(new BigDecimal("8"));
        request.setExternalNo("WO202612169999");
        return request;
    }
}
