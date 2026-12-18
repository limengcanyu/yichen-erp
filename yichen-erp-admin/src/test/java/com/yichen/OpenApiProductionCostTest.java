package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.framework.config.TenantContext;
import com.yichen.openapi.dto.StockWriteRequest;
import com.yichen.openapi.dto.StockWriteResponse;
import com.yichen.openapi.service.OpenApiWriteService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M22-A 产成品按工单材料成本定价：ERP 收到「材料成本总额」后自己除数量算单价。
 *
 * 口径（见 docs/finished-goods-material-cost-design.md）：
 *   - 传总额不传单价，避免两边各舍入一次；
 *   - 显式 price 优先于 materialCostAmount；
 *   - 金额缺省/为 0 时退回原有定价（沿用结存成本），绝不按 0 入账；
 *   - 4 位单价带来的尾差写进流水 remark，不能只活在响应里。
 */
class OpenApiProductionCostTest extends PostgresIntegrationTest {

    private static final Long MATERIAL = 880401L;
    private static final Long WAREHOUSE = 880402L;
    private static final String APP_KEY = "ak_prod_cost_test";

    @Autowired private OpenApiWriteService writeService;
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
            material.setCode("OA-PROD-MAT");
            material.setName("产成品成本测试物料");
            material.setUnit("PCS");
            material.setStatus("ENABLED");
            material.setDeleted(false);
            materialMapper.insert(material);
        }
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse warehouse = new BaseWarehouse();
            warehouse.setId(WAREHOUSE);
            warehouse.setCode("OA-PROD-WH");
            warehouse.setName("产成品成本测试仓");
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
    @DisplayName("材料成本总额入账：单价 = 总额/数量，尾差进流水备注")
    void materialCostDividedByQty() {
        // 100 / 3 = 33.3333（4 位），入账 99.9999，尾差 -0.0001（小于 1 分，不写尾差说明）
        StockWriteResponse resp = writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND,
                request("PC-IN-1", "3", null, new BigDecimal("100"), "WO-COST-0001"), "h-pc-1");

        assertEquals(0, new BigDecimal("33.3333").compareTo(resp.getUnitCost()), "单价 4 位 HALF_UP");
        assertEquals(0, new BigDecimal("99.9999").compareTo(resp.getCostAmount()), "入账金额 = 单价 × 数量");
        BigDecimal booked = jdbc.queryForObject(
                "SELECT cost_amount FROM inv_transaction WHERE material_id = ? AND biz_no = ?",
                BigDecimal.class, MATERIAL, "WO-COST-0001");
        assertEquals(0, new BigDecimal("99.9999").compareTo(booked), "流水金额与响应一致");

        String remark = jdbc.queryForObject(
                "SELECT remark FROM inv_transaction WHERE material_id = ? AND biz_no = ?",
                String.class, MATERIAL, "WO-COST-0001");
        assertNotNull(remark);
        assertTrue(remark.contains("材料 100"), "归集金额要留痕，实际：" + remark);
    }

    @Test
    @DisplayName("尾差达 1 分要写进备注：1000 摊 300 件，单价 4 位后入账 999.99")
    void roundingGapRecorded() {
        // 1000 / 300 = 3.3333（4 位）→ 3.3333 × 300 = 999.99，差 0.01 已到分位
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND,
                request("PC-IN-2", "300", null, new BigDecimal("1000"), "WO-COST-0002"), "h-pc-2");

        String remark = jdbc.queryForObject(
                "SELECT remark FROM inv_transaction WHERE material_id = ? AND biz_no = ?",
                String.class, MATERIAL, "WO-COST-0002");
        assertNotNull(remark);
        assertTrue(remark.contains("材料 1000"), "归集金额：" + remark);
        assertTrue(remark.contains("入账 999.99"), "分位尾差必须写出来：" + remark);
        assertTrue(remark.contains("尾差 -0.01"), "尾差符号与数值：" + remark);
    }

    @Test
    @DisplayName("显式 price 优先：同时传价与归集金额时以调用方价格为准")
    void explicitPriceWins() {
        StockWriteResponse resp = writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND,
                request("PC-IN-3", "5", new BigDecimal("12"), new BigDecimal("100"), "WO-COST-0003"), "h-pc-3");

        assertEquals(0, new BigDecimal("12").compareTo(resp.getUnitCost()), "显式价 12 生效，不被 100/5=20 覆盖");
        assertEquals(0, new BigDecimal("60").compareTo(resp.getCostAmount()));
        String remark = jdbc.queryForObject(
                "SELECT remark FROM inv_transaction WHERE material_id = ? AND biz_no = ?",
                String.class, MATERIAL, "WO-COST-0003");
        assertFalse(remark != null && remark.contains("工单成本归集"), "以显式价入账时不写归集说明");
    }

    @Test
    @DisplayName("三项成本合计定价（M22-C）：材料 + 人工 + 费用一起摊到数量上")
    void workOrderFullCost() {
        // (3.2 + 8 + 1.6) / 2 = 6.4
        StockWriteRequest req = request("PC-IN-7", "2", null, new BigDecimal("3.2"), "WO-COST-0007");
        req.setLaborCostAmount(new BigDecimal("8"));
        req.setOverheadCostAmount(new BigDecimal("1.6"));
        StockWriteResponse resp = writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND, req, "h-pc-7");

        assertEquals(0, new BigDecimal("6.4").compareTo(resp.getUnitCost()), "含人工与费用的单价");
        assertEquals(0, new BigDecimal("12.8").compareTo(resp.getCostAmount()));
        String remark = jdbc.queryForObject(
                "SELECT remark FROM inv_transaction WHERE material_id = ? AND biz_no = ?",
                String.class, MATERIAL, "WO-COST-0007");
        assertTrue(remark.contains("材料 3.2"), "材料分项：" + remark);
        assertTrue(remark.contains("人工 8"), "人工分项要能看出是多少：" + remark);
        assertTrue(remark.contains("费用 1.6"), "费用分项：" + remark);
    }

    @Test
    @DisplayName("只有人工也要定价：材料未归集不等于整单没成本")
    void laborOnlyStillPrices() {
        StockWriteRequest req = request("PC-IN-8", "4", null, null, "WO-COST-0008");
        req.setLaborCostAmount(new BigDecimal("20"));
        StockWriteResponse resp = writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND, req, "h-pc-8");

        assertEquals(0, new BigDecimal("5").compareTo(resp.getUnitCost()), "20 / 4 = 5");
        String remark = jdbc.queryForObject(
                "SELECT remark FROM inv_transaction WHERE material_id = ? AND biz_no = ?",
                String.class, MATERIAL, "WO-COST-0008");
        assertTrue(remark.contains("人工 20"), "只有人工时不应出现材料分项：" + remark);
        assertFalse(remark.contains("材料"), "材料为 0 不写分项：" + remark);
    }

    @Test
    @DisplayName("金额缺省或为 0 不按 0 入账：退回沿用结存成本")
    void zeroOrMissingCostFallsBack() {
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND,
                request("PC-IN-4", "4", new BigDecimal("25"), null, "WO-COST-0004"), "h-pc-4");

        // 传 0：视为没有归集数据，沿用结存 25，而不是把成本打成 0
        StockWriteResponse zero = writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND,
                request("PC-IN-5", "2", null, BigDecimal.ZERO, "WO-COST-0005"), "h-pc-5");
        assertEquals(0, new BigDecimal("25").compareTo(zero.getUnitCost()), "0 不当真值，沿用结存成本");
        assertEquals(0, new BigDecimal("50").compareTo(zero.getCostAmount()));

        StockWriteResponse missing = writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND,
                request("PC-IN-6", "2", null, null, "WO-COST-0006"), "h-pc-6");
        assertEquals(0, new BigDecimal("25").compareTo(missing.getUnitCost()));
    }

    // ---------------------------------------------------------------- 辅助

    private StockWriteRequest request(String idemKey, String qty, BigDecimal price,
                                      BigDecimal materialCostAmount, String externalNo) {
        StockWriteRequest request = new StockWriteRequest();
        request.setIdempotencyKey(idemKey);
        request.setMaterialId(MATERIAL);
        request.setWarehouseId(WAREHOUSE);
        request.setQuantity(new BigDecimal(qty));
        request.setPrice(price);
        request.setMaterialCostAmount(materialCostAmount);
        request.setExternalNo(externalNo);
        return request;
    }
}
