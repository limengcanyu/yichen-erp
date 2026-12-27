package com.yichen;

import com.yichen.common.BusinessException;
import com.yichen.framework.config.TenantContext;
import com.yichen.openapi.dto.OpenBatchStockView;
import com.yichen.openapi.service.OpenApiBatchQueryService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M112 批次级可用库存（MES 领料选批的数据源）。
 *
 * <p>三条硬规则各自有用例锁死：不返回 {@code DEFAULT} 桶、可用量只用 {@code quantity}、
 * FEFO 排序（无到期日排最后）。档案缺失不算错误，属性留 null。
 */
class OpenApiBatchQueryTest extends PostgresIntegrationTest {

    private static final Long MATERIAL_A = 881101L;
    private static final Long MATERIAL_B = 881102L;
    private static final Long WAREHOUSE = 1L;

    @Autowired
    private OpenApiBatchQueryService batchQueryService;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        clean();
        jdbc.update("INSERT INTO base_material (id, tenant_id, code, name, unit, status) "
                + "VALUES (?, 1, 'MAT-BAT-A', '批次A', 'PCS', 'ENABLED')", MATERIAL_A);
        jdbc.update("INSERT INTO base_material (id, tenant_id, code, name, unit, status) "
                + "VALUES (?, 1, 'MAT-BAT-B', '批次B', 'PCS', 'ENABLED')", MATERIAL_B);
    }

    @AfterEach
    void tearDown() {
        clean();
        TenantContext.clear();
    }

    @Test
    @DisplayName("多批次的桶全部返回，含可用/锁定/质检/冻结/成本与物料编码")
    void returnsBatchBucketsForMaterials() {
        stock(8811101L, MATERIAL_A, WAREHOUSE, "B-0001", "10", "1", "0", "0", "12.5");
        stock(8811102L, MATERIAL_A, WAREHOUSE, "B-0002", "6", "0", "2", "1", "11");

        List<OpenBatchStockView> rows = batchQueryService.batches(List.of(MATERIAL_A), WAREHOUSE, true);

        assertEquals(2, rows.size());
        OpenBatchStockView first = rows.stream().filter(r -> "B-0001".equals(r.getBatchNo())).findFirst().orElseThrow();
        assertEquals(MATERIAL_A, first.getMaterialId());
        assertEquals("MAT-BAT-A", first.getMaterialCode(), "要带物料编码，下游不必再查主数据");
        assertEquals(0, new BigDecimal("10").compareTo(first.getQuantity()), "可用量 = quantity，不扣 locked");
        assertEquals(0, new BigDecimal("1").compareTo(first.getLockedQty()), "锁定量单独给出");
        assertEquals(0, new BigDecimal("12.5").compareTo(first.getCostPrice()));
        OpenBatchStockView second = rows.stream().filter(r -> "B-0002".equals(r.getBatchNo())).findFirst().orElseThrow();
        assertEquals(0, new BigDecimal("2").compareTo(second.getQcQty()));
        assertEquals(0, new BigDecimal("1").compareTo(second.getBlockedQty()));
    }

    @Test
    @DisplayName("DEFAULT 桶绝不返回：它的语义是「该物料不按批次管理」")
    void excludesDefaultBucket() {
        stock(8811110L, MATERIAL_A, WAREHOUSE, "DEFAULT", "100", "0", "0", "0", "10");
        stock(8811111L, MATERIAL_B, WAREHOUSE, "DEFAULT", "50", "0", "0", "0", "10");

        assertTrue(batchQueryService.batches(List.of(MATERIAL_A, MATERIAL_B), WAREHOUSE, true).isEmpty(),
                "只有 DEFAULT 桶时必须返回空：下游据此走「不选批次、ERP 自动 FIFO」");
    }

    @Test
    @DisplayName("onlyAvailable=true 过滤零可用量，false 时保留")
    void onlyAvailableFiltersZeroQty() {
        stock(8811120L, MATERIAL_A, WAREHOUSE, "B-EMPTY", "0", "0", "0", "0", "10");
        stock(8811121L, MATERIAL_A, WAREHOUSE, "B-HAS", "3", "0", "0", "0", "10");

        List<OpenBatchStockView> available = batchQueryService.batches(List.of(MATERIAL_A), WAREHOUSE, true);
        assertEquals(1, available.size(), "零可用量默认不返回");
        assertEquals("B-HAS", available.get(0).getBatchNo());

        List<OpenBatchStockView> all = batchQueryService.batches(List.of(MATERIAL_A), WAREHOUSE, false);
        assertEquals(2, all.size(), "onlyAvailable=false 时零量桶也要返回");
    }

    @Test
    @DisplayName("左连批次档案：效期/供应商批号/检验状态/来源单号带出来")
    void joinsBatchArchiveAttributes() {
        stock(8811130L, MATERIAL_A, WAREHOUSE, "B-ARCH", "8", "0", "0", "0", "10");
        archive(8811131L, MATERIAL_A, "B-ARCH", LocalDate.of(2027, 3, 1), "SUP-7788", "PASSED",
                "PURCHASE", "PR202612010001", "ACTIVE");

        OpenBatchStockView view = batchQueryService.batches(List.of(MATERIAL_A), WAREHOUSE, true).get(0);

        assertEquals(LocalDate.of(2027, 3, 1), view.getExpiryDate());
        assertEquals("SUP-7788", view.getSupplierBatchNo());
        assertEquals("PASSED", view.getInspectionStatus());
        assertEquals("PURCHASE", view.getSourceType());
        assertEquals("PR202612010001", view.getSourceDocNo());
        assertEquals("ACTIVE", view.getBatchStatus());
    }

    @Test
    @DisplayName("没有档案的桶照常返回，属性为 null 而不是报错或丢行")
    void missingArchiveReturnsNulls() {
        stock(8811140L, MATERIAL_A, WAREHOUSE, "B-NOARCH", "4", "0", "0", "0", "10");

        List<OpenBatchStockView> rows = batchQueryService.batches(List.of(MATERIAL_A), WAREHOUSE, true);

        assertEquals(1, rows.size(), "档案缺失不该让台账行消失（盘盈/手工调账会造出无档案的桶）");
        assertNull(rows.get(0).getExpiryDate());
        assertNull(rows.get(0).getBatchStatus());
        assertEquals(0, new BigDecimal("4").compareTo(rows.get(0).getQuantity()));
    }

    @Test
    @DisplayName("FEFO 排序：先到期先出，无到期日排最后，同组按批号")
    void sortsByExpiryThenBatchNo() {
        stock(8811150L, MATERIAL_A, WAREHOUSE, "B-LATE", "1", "0", "0", "0", "10");
        stock(8811151L, MATERIAL_A, WAREHOUSE, "B-NOEXP-Z", "1", "0", "0", "0", "10");
        stock(8811152L, MATERIAL_A, WAREHOUSE, "B-EARLY", "1", "0", "0", "0", "10");
        stock(8811153L, MATERIAL_A, WAREHOUSE, "B-NOEXP-A", "1", "0", "0", "0", "10");
        archive(8811160L, MATERIAL_A, "B-LATE", LocalDate.of(2027, 12, 31), null, "NONE", "PURCHASE", null, "ACTIVE");
        archive(8811161L, MATERIAL_A, "B-EARLY", LocalDate.of(2027, 1, 15), null, "NONE", "PURCHASE", null, "ACTIVE");

        List<String> order = batchQueryService.batches(List.of(MATERIAL_A), WAREHOUSE, true)
                .stream().map(OpenBatchStockView::getBatchNo).toList();

        assertEquals(List.of("B-EARLY", "B-LATE", "B-NOEXP-A", "B-NOEXP-Z"), order,
                "有到期日按月升序在前，无到期日 NULLS LAST 再按批号");
    }

    @Test
    @DisplayName("超过 50 个物料抛 10001，仓库缺失也抛 10001")
    void rejectsMoreThanFiftyMaterials() {
        List<Long> tooMany = LongStream.rangeClosed(1, 51).boxed().toList();

        BusinessException e = assertThrows(BusinessException.class,
                () -> batchQueryService.batches(tooMany, WAREHOUSE, true));
        assertTrue(e.getMessage().contains("50"), "报错要点名上限，实际=" + e.getMessage());

        BusinessException noWarehouse = assertThrows(BusinessException.class,
                () -> batchQueryService.batches(List.of(MATERIAL_A), null, true));
        assertTrue(noWarehouse.getMessage().contains("仓库"), "仓库必填，实际=" + noWarehouse.getMessage());
    }

    @Test
    @DisplayName("跨租户不可见")
    void otherTenantBatchesInvisible() {
        jdbc.update("INSERT INTO inv_stock (id, tenant_id, material_id, warehouse_id, batch_no, "
                + "quantity, qc_qty, blocked_qty, locked_qty, cost_price, status) "
                + "VALUES (8811170, 2, ?, ?, 'B-T2', 9, 0, 0, 0, 10, 'ENABLED')", MATERIAL_A, WAREHOUSE);

        assertTrue(batchQueryService.batches(List.of(MATERIAL_A), WAREHOUSE, true).isEmpty(),
                "租户 1 不能看见租户 2 的批次桶");
    }

    // ---------------- 夹具 ----------------

    private void clean() {
        jdbc.update("DELETE FROM inv_stock WHERE material_id IN (?,?)", MATERIAL_A, MATERIAL_B);
        jdbc.update("DELETE FROM base_batch WHERE material_id IN (?,?)", MATERIAL_A, MATERIAL_B);
        jdbc.update("DELETE FROM base_material WHERE id IN (?,?)", MATERIAL_A, MATERIAL_B);
    }

    private void stock(Long id, Long material, Long warehouse, String batch, String qty,
                       String locked, String qc, String blocked, String price) {
        jdbc.update("INSERT INTO inv_stock (id, tenant_id, material_id, warehouse_id, batch_no, "
                + "quantity, locked_qty, qc_qty, blocked_qty, cost_price, status) "
                + "VALUES (?, 1, ?, ?, ?, ?, ?, ?, ?, ?, 'ENABLED')",
                id, material, warehouse, batch, new BigDecimal(qty), new BigDecimal(locked),
                new BigDecimal(qc), new BigDecimal(blocked), new BigDecimal(price));
    }

    private void archive(Long id, Long material, String batchNo, LocalDate expiry, String supplierBatchNo,
                         String inspection, String sourceType, String sourceDocNo, String status) {
        jdbc.update("INSERT INTO base_batch (id, tenant_id, material_id, batch_no, supplier_batch_no, "
                + "expiry_date, inspection_status, source_type, source_doc_no, status) "
                + "VALUES (?, 1, ?, ?, ?, ?, ?, ?, ?, ?)",
                id, material, batchNo, supplierBatchNo, expiry, inspection, sourceType, sourceDocNo, status);
    }
}
