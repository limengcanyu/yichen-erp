package com.yichen;

import com.yichen.common.BusinessException;
import com.yichen.framework.config.TenantContext;
import com.yichen.openapi.dto.OpenStockSummaryView;
import com.yichen.openapi.service.OpenApiQueryService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.util.List;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M24-B 按物料批量汇总库存：MRP 净需求抵减的第一来源。
 *
 * <p>口径：跨仓跨批求和；可用量只算 {@code quantity}（非限制），质检/冻结单独返回不进可用；
 * 没台账行的物料不出现在结果里（= 结存 0）；超过 50 个抛 10001 而不是静默截断。
 */
class OpenApiStockSummaryTest extends PostgresIntegrationTest {

    private static final Long MATERIAL_A = 880901L;
    private static final Long MATERIAL_B = 880902L;
    private static final Long MATERIAL_C = 880903L;

    @Autowired
    private OpenApiQueryService queryService;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("DELETE FROM inv_stock WHERE material_id IN (?,?,?)", MATERIAL_A, MATERIAL_B, MATERIAL_C);
        jdbc.update("DELETE FROM base_material WHERE id IN (?,?,?)", MATERIAL_A, MATERIAL_B, MATERIAL_C);
        seed();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("多仓多批汇总成一行：可用只算非限制，质检与冻结单独给出")
    void sumsAcrossWarehousesAndBatches() {
        stock(8809101L, MATERIAL_A, 1L, "DEFAULT", "10", "0", "0");
        stock(8809102L, MATERIAL_A, 2L, "B20261201", "5.5", "0", "0");
        stock(8809103L, MATERIAL_A, 1L, "B20261202", "0", "3", "2");

        List<OpenStockSummaryView> rows = queryService.stockSummary(List.of(MATERIAL_A));

        assertEquals(1, rows.size(), "同物料多仓多批要汇总成一行");
        OpenStockSummaryView v = rows.get(0);
        assertEquals(MATERIAL_A, v.getMaterialId());
        assertEquals(0, new BigDecimal("15.5").compareTo(v.getAvailableQty()), "可用 = 10 + 5.5");
        assertEquals(0, new BigDecimal("3").compareTo(v.getQcQty()), "质检库存单独给出");
        assertEquals(0, new BigDecimal("2").compareTo(v.getBlockedQty()), "冻结库存单独给出");
        assertEquals(0, new BigDecimal("15.5").compareTo(v.getAvailableQty()), "质检/冻结绝不能混进可用量");
    }

    @Test
    @DisplayName("没有台账行的物料不出现在结果里（= 结存 0，不是缺失）")
    void skipsMaterialsWithoutStock() {
        stock(8809110L, MATERIAL_A, 1L, "DEFAULT", "7", "0", "0");

        List<OpenStockSummaryView> rows = queryService.stockSummary(List.of(MATERIAL_A, MATERIAL_B));

        assertEquals(1, rows.size(), "只有 A 有台账，B 不应补 0 行");
        assertEquals(MATERIAL_A, rows.get(0).getMaterialId());
    }

    @Test
    @DisplayName("超过 50 个物料抛 10001，不能静默只算前 50 个")
    void rejectsTooManyMaterials() {
        List<Long> tooMany = LongStream.rangeClosed(1, 51).boxed().toList();

        BusinessException e = assertThrows(BusinessException.class, () -> queryService.stockSummary(tooMany));
        assertTrue(e.getMessage().contains("50"), "报错要点名上限，实际=" + e.getMessage());
    }

    @Test
    @DisplayName("空入参与重复入参：空返回空列表，重复只算一次")
    void handlesEmptyAndDuplicates() {
        assertTrue(queryService.stockSummary(null).isEmpty());
        assertTrue(queryService.stockSummary(List.of()).isEmpty());

        stock(8809120L, MATERIAL_B, 3L, "DEFAULT", "2", "0", "0");
        List<OpenStockSummaryView> rows = queryService.stockSummary(List.of(MATERIAL_B, MATERIAL_B));
        assertEquals(1, rows.size(), "重复 id 去重后只回一行");
        assertEquals(0, new BigDecimal("2").compareTo(rows.get(0).getAvailableQty()),
                "去重不能把同一行算两遍");
    }

    // ---------------- 夹具 ----------------

    private void seed() {
        for (Object[] m : new Object[][]{
                {MATERIAL_A, "MAT-SUM-A", "汇总A"},
                {MATERIAL_B, "MAT-SUM-B", "汇总B"},
                {MATERIAL_C, "MAT-SUM-C", "汇总C"}}) {
            jdbc.update("INSERT INTO base_material (id, tenant_id, code, name, unit, status) "
                    + "VALUES (?, 1, ?, ?, 'PCS', 'ENABLED')", m[0], m[1], m[2]);
        }
        jdbc.update("INSERT INTO base_warehouse (id, tenant_id, code, name, status) "
                + "VALUES (2, 1, 'WH-SUM2', '汇总副仓', 'ENABLED') ON CONFLICT DO NOTHING");
        jdbc.update("INSERT INTO base_warehouse (id, tenant_id, code, name, status) "
                + "VALUES (3, 1, 'WH-SUM3', '汇总三仓', 'ENABLED') ON CONFLICT DO NOTHING");
    }

    private void stock(Long id, Long material, Long warehouse, String batch,
                       String qty, String qc, String blocked) {
        jdbc.update("INSERT INTO inv_stock (id, tenant_id, material_id, warehouse_id, batch_no, "
                + "quantity, qc_qty, blocked_qty, locked_qty, cost_price, status) "
                + "VALUES (?, 1, ?, ?, ?, ?, ?, ?, 0, 10, 'ENABLED')",
                id, material, warehouse, batch,
                new BigDecimal(qty), new BigDecimal(qc), new BigDecimal(blocked));
    }
}
