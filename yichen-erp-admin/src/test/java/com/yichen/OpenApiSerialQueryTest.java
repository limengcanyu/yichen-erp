package com.yichen;

import com.yichen.base.dto.SerialAvailableView;
import com.yichen.base.service.SerialService;
import com.yichen.framework.config.TenantContext;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M67 「某物料在某仓可选的序列号」查询（MES 领料选号弹窗的数据来源）。
 *
 * <p>口径：数量事实只认 inv_stock（非限制量 &gt; 0）；档案侧只认 ACTIVE 未删档；
 * 非 SERIAL 物料 / 不存在的物料返回空数组而不是报错（选择器不该因为查错物料就整页 500）。
 */
class OpenApiSerialQueryTest extends PostgresIntegrationTest {

    private static final Long SERIAL_MAT = 8_907_001L;
    private static final Long LOT_MAT = 8_907_002L;
    private static final Long WH_MAIN = 1L;
    private static final Long WH_OTHER = 8_907_101L;

    @Autowired
    private SerialService serialService;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("DELETE FROM inv_stock WHERE material_id IN (?,?)", SERIAL_MAT, LOT_MAT);
        jdbc.update("DELETE FROM base_serial WHERE material_id IN (?,?)", SERIAL_MAT, LOT_MAT);
        jdbc.update("DELETE FROM base_material WHERE id IN (?,?)", SERIAL_MAT, LOT_MAT);
        jdbc.update("INSERT INTO base_warehouse (id, tenant_id, code, name, status) "
                + "VALUES (?, 1, 'WH-SN-QRY', '选号测试仓', 'ENABLED') ON CONFLICT DO NOTHING", WH_OTHER);
        jdbc.update("INSERT INTO base_material (id, tenant_id, code, name, unit, status, tracking) "
                + "VALUES (?, 1, 'SN-QRY-01', '选号测试件', 'PCS', 'ENABLED', 'SERIAL')", SERIAL_MAT);
        jdbc.update("INSERT INTO base_material (id, tenant_id, code, name, unit, status, tracking) "
                + "VALUES (?, 1, 'LOT-QRY-01', '选号批次件', 'PCS', 'ENABLED', 'LOT')", LOT_MAT);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("只列「有非限制量 + 档案 ACTIVE」的号：已出库/被冻结/已删档/仅质检量都不出现")
    void listsOnlyAvailableSerials() {
        serial("SN-QRY-A", "ACTIVE");
        serial("SN-QRY-B", "ACTIVE");
        serial("SN-QRY-FROZEN", "FROZEN");
        serial("SN-QRY-GONE", "ACTIVE");
        serial("SN-QRY-QC", "ACTIVE");
        stock(8_907_201L, "SN-QRY-A", WH_MAIN, "1", "0", 100);
        stock(8_907_202L, "SN-QRY-B", WH_MAIN, "1", "0", 100);
        stock(8_907_203L, "SN-QRY-FROZEN", WH_MAIN, "1", "0", 100);
        stock(8_907_204L, "SN-QRY-GONE", WH_MAIN, "0", "0", 100);
        stock(8_907_205L, "SN-QRY-QC", WH_MAIN, "0", "1", 100);
        jdbc.update("UPDATE base_serial SET deleted = TRUE WHERE serial_no = 'SN-QRY-B'");

        List<SerialAvailableView> rows = serialService.availableForIssue(SERIAL_MAT, WH_MAIN, null, 50);

        assertEquals(1, rows.size(), "只在库且档案 ACTIVE 的件可选，实际=" + rows.stream()
                .map(SerialAvailableView::getSerialNo).toList());
        assertEquals("SN-QRY-A", rows.get(0).getSerialNo());
        assertEquals(0, BigDecimal.ONE.compareTo(rows.get(0).getQuantity()));
        assertEquals(0, new BigDecimal("100").compareTo(rows.get(0).getCostPrice()), "选择器要带成本给仓管核对");
    }

    @Test
    @DisplayName("按仓与关键字过滤：别的仓的同物料号不出现，关键字走模糊匹配")
    void filtersByWarehouseAndKeyword() {
        serial("SN-QRY-A1", "ACTIVE");
        serial("SN-QRY-A2", "ACTIVE");
        serial("SN-QRY-B1", "ACTIVE");
        stock(8_907_211L, "SN-QRY-A1", WH_MAIN, "1", "0", 100);
        stock(8_907_212L, "SN-QRY-A2", WH_OTHER, "1", "0", 100);
        stock(8_907_213L, "SN-QRY-B1", WH_MAIN, "1", "0", 100);

        assertEquals(List.of("SN-QRY-A2"), serialNos(serialService.availableForIssue(SERIAL_MAT, WH_OTHER, null, 50)));
        assertEquals(List.of("SN-QRY-A1"), serialNos(serialService.availableForIssue(SERIAL_MAT, WH_MAIN, "A", 50)));
        assertEquals(List.of("SN-QRY-A1", "SN-QRY-A2", "SN-QRY-B1"),
                serialNos(serialService.availableForIssue(SERIAL_MAT, null, "QRY", 50)),
                "不传仓 = 不限仓（全局挑号），三个号都要在");
    }

    @Test
    @DisplayName("非 SERIAL 物料、不存在的物料、空 id 一律回空数组（选择器不许 500）")
    void nonSerialOrMissingReturnsEmpty() {
        serial("SN-QRY-C1", "ACTIVE");
        stock(8_907_221L, "SN-QRY-C1", WH_MAIN, "1", "0", 100);

        assertTrue(serialService.availableForIssue(LOT_MAT, WH_MAIN, null, 50).isEmpty());
        assertTrue(serialService.availableForIssue(8_907_999L, WH_MAIN, null, 50).isEmpty());
        assertTrue(serialService.availableForIssue(null, WH_MAIN, null, 50).isEmpty());
    }

    @Test
    @DisplayName("条数受 limit 约束：limit=1 只回 1 行，limit=0 被钳到至少 1 行（不返回空页）")
    void respectsLimitFloor() {
        serial("SN-QRY-D1", "ACTIVE");
        serial("SN-QRY-D2", "ACTIVE");
        stock(8_907_231L, "SN-QRY-D1", WH_MAIN, "1", "0", 100);
        stock(8_907_232L, "SN-QRY-D2", WH_MAIN, "1", "0", 100);

        assertEquals(1, serialService.availableForIssue(SERIAL_MAT, WH_MAIN, null, 1).size());
        assertEquals(1, serialService.availableForIssue(SERIAL_MAT, WH_MAIN, null, 0).size());
        assertEquals(2, serialService.availableForIssue(SERIAL_MAT, WH_MAIN, null, 50).size());
    }

    // ---------------- 夹具 ----------------

    private List<String> serialNos(List<SerialAvailableView> rows) {
        return rows.stream().map(SerialAvailableView::getSerialNo).toList();
    }

    private void serial(String serialNo, String status) {
        jdbc.update("INSERT INTO base_serial (id, tenant_id, material_id, serial_no, production_date, "
                        + "warranty_end, inspection_status, source_type, status, version, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, ?, 'NONE', 'PURCHASE', ?, 0, FALSE)",
                8_907_300L + Math.abs(serialNo.hashCode() % 600), SERIAL_MAT, serialNo,
                LocalDate.of(2026, 12, 1), LocalDate.of(2027, 12, 1), status);
    }

    private void stock(Long id, String serialNo, Long warehouseId, String qty, String qcQty, int costPrice) {
        jdbc.update("INSERT INTO inv_stock (id, tenant_id, material_id, warehouse_id, batch_no, "
                        + "quantity, qc_qty, blocked_qty, locked_qty, cost_price, status) "
                        + "VALUES (?, 1, ?, ?, ?, ?, ?, 0, 0, ?, 'ENABLED')",
                id, SERIAL_MAT, warehouseId, serialNo,
                new BigDecimal(qty), new BigDecimal(qcQty), new BigDecimal(costPrice));
    }
}
