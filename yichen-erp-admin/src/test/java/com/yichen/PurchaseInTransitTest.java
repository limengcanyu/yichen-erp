package com.yichen;

import com.yichen.support.PostgresIntegrationTest;
import com.yichen.framework.config.TenantContext;
import com.yichen.openapi.dto.PurchaseInTransitView;
import com.yichen.openapi.service.OpenApiQueryService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M12-B 采购在途：已审核未收货的 PO 差额 + 未转单的 PR 量。
 *
 * <p>夹具用 jdbc 直接造单据（本类只验聚合口径，不走状态机——状态机由
 * {@link PurchaseRequisitionTest} / {@link CoreBusinessFlowTest} 覆盖）。
 */
class PurchaseInTransitTest extends PostgresIntegrationTest {

    private static final Long MATERIAL_A = 880401L;
    private static final Long MATERIAL_B = 880402L;
    private static final Long MATERIAL_C = 880403L;
    private static final Long SUPPLIER = 880404L;

    @Autowired private OpenApiQueryService queryService;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("DELETE FROM purchase_order_item WHERE material_id IN (?,?,?)", MATERIAL_A, MATERIAL_B, MATERIAL_C);
        jdbc.update("DELETE FROM purchase_order WHERE supplier_id = ?", SUPPLIER);
        jdbc.update("DELETE FROM pur_requisition_item WHERE material_id IN (?,?,?)", MATERIAL_A, MATERIAL_B, MATERIAL_C);
        jdbc.update("DELETE FROM pur_requisition WHERE doc_no LIKE 'PR-INTRANSIT%'");
    }

    @Test
    @DisplayName("在途 = 已审核 PO 未收货差额 + 待审批/已审批 PR；草稿 PO、已关闭 PR、已收满行都不算")
    void aggregatesOpenPurchaseAndRequisition() {
        // 已审核 PO：A 收 100 / 订 414 → 在途 314；B 已收满 → 不算
        insertOrder(8804101L, "PO-INTRANSIT-001", "APPROVED");
        insertOrderItem(8804201L, 8804101L, MATERIAL_A, "414", "100");
        insertOrderItem(8804202L, 8804101L, MATERIAL_B, "10", "10");
        // 同一物料第二张已审核 PO：再在途 6，张数应为 2
        insertOrder(8804102L, "PO-INTRANSIT-002", "APPROVED");
        insertOrderItem(8804203L, 8804102L, MATERIAL_A, "6", "0");
        // 草稿 PO 不算
        insertOrder(8804103L, "PO-INTRANSIT-003", "DRAFT");
        insertOrderItem(8804204L, 8804103L, MATERIAL_B, "99", "0");

        insertRequisition(8804301L, "PR-INTRANSIT-001", "SUBMITTED");
        insertRequisitionItem(8804401L, 8804301L, MATERIAL_A, "12");
        insertRequisition(8804302L, "PR-INTRANSIT-002", "APPROVED");
        insertRequisitionItem(8804402L, 8804302L, MATERIAL_C, "7");
        // 已关闭 / 已转单的 PR 不算
        insertRequisition(8804303L, "PR-INTRANSIT-003", "CLOSED");
        insertRequisitionItem(8804403L, 8804303L, MATERIAL_A, "500");
        insertRequisition(8804304L, "PR-INTRANSIT-004", "CONVERTED");
        insertRequisitionItem(8804404L, 8804304L, MATERIAL_A, "300");

        List<PurchaseInTransitView> views = queryService.purchaseInTransit(
                List.of(MATERIAL_A, MATERIAL_B, MATERIAL_C));

        assertEquals(2, views.size(), "B 无在途不该出现");
        PurchaseInTransitView a = views.stream()
                .filter(v -> MATERIAL_A.equals(v.getMaterialId())).findFirst().orElseThrow();
        assertEquals(0, new BigDecimal("320").compareTo(a.getPurchaseOrderQty()),
                "只算未收货差额，实际=" + a.getPurchaseOrderQty() + " 单数=" + a.getOpenOrderCount());
        assertEquals(0, new BigDecimal("12").compareTo(a.getRequisitionQty()), "只用待审批/已审批 PR");
        assertEquals(0, new BigDecimal("332").compareTo(a.getInTransitQty()),
                "在途合计，实际=" + a.getInTransitQty() + " PO=" + a.getPurchaseOrderQty()
                        + " PR=" + a.getRequisitionQty());
        assertEquals(2, a.getOpenOrderCount(), "两张已审核 PO");

        PurchaseInTransitView c = views.stream()
                .filter(v -> MATERIAL_C.equals(v.getMaterialId())).findFirst().orElseThrow();
        assertEquals(0, BigDecimal.ZERO.compareTo(c.getPurchaseOrderQty()));
        assertEquals(0, new BigDecimal("7").compareTo(c.getInTransitQty()));
        assertEquals(0, c.getOpenOrderCount());
    }

    @Test
    @DisplayName("无在途物料不返回（与「查询失败」区分开）")
    void omitsMaterialsWithoutInTransit() {
        insertOrder(8804111L, "PO-INTRANSIT-011", "APPROVED");
        insertOrderItem(8804211L, 8804111L, MATERIAL_C, "5", "5");

        assertTrue(queryService.purchaseInTransit(List.of(MATERIAL_C)).isEmpty());
        assertTrue(queryService.purchaseInTransit(List.of()).isEmpty());
    }

    @Test
    @DisplayName("部分转单的 PR 只算未转剩余量，已转部分不重复计入（真机 MAT-002 曾高估 37）")
    void partiallyConvertedRequisitionCountsRemainingOnly() {
        insertRequisition(8804311L, "PR-INTRANSIT-011", "APPROVED");
        // 84 件里已转 37（converted_qty），PO 差额单独算，PR 侧只剩 47
        insertRequisitionItem(8804411L, 8804311L, MATERIAL_A, "84", "37");
        // 完全未转的行照常全量
        insertRequisitionItem(8804412L, 8804311L, MATERIAL_C, "10", "0");
        // 已全部转完（剩余 0）不应贡献在途
        insertRequisitionItem(8804413L, 8804311L, MATERIAL_B, "5", "5");

        List<PurchaseInTransitView> views = queryService.purchaseInTransit(
                List.of(MATERIAL_A, MATERIAL_B, MATERIAL_C));

        assertEquals(2, views.size(), "B 剩余 0 不该出现");
        PurchaseInTransitView a = views.stream()
                .filter(v -> MATERIAL_A.equals(v.getMaterialId())).findFirst().orElseThrow();
        assertEquals(0, new BigDecimal("47").compareTo(a.getRequisitionQty()),
                "只算未转剩余量，实际=" + a.getRequisitionQty());
        PurchaseInTransitView c = views.stream()
                .filter(v -> MATERIAL_C.equals(v.getMaterialId())).findFirst().orElseThrow();
        assertEquals(0, new BigDecimal("10").compareTo(c.getRequisitionQty()));
    }

    private void insertOrder(Long id, String docNo, String status) {
        jdbc.update("INSERT INTO purchase_order (id, tenant_id, doc_no, supplier_id, order_date, total_amount, "
                        + "status, version, deleted) VALUES (?, 1, ?, ?, ?, 0, ?, 0, FALSE)",
                id, docNo, SUPPLIER, LocalDate.now(), status);
    }

    private void insertOrderItem(Long id, Long orderId, Long materialId, String quantity, String receivedQty) {
        jdbc.update("INSERT INTO purchase_order_item (id, tenant_id, order_id, material_id, quantity, price, amount, "
                        + "received_qty, status, version, deleted) VALUES (?, 1, ?, ?, ?, 1, ?, ?, 'ENABLED', 0, FALSE)",
                id, orderId, materialId, new BigDecimal(quantity), new BigDecimal(quantity),
                new BigDecimal(receivedQty));
    }

    private void insertRequisition(Long id, String docNo, String status) {
        jdbc.update("INSERT INTO pur_requisition (id, tenant_id, doc_no, status, source_type, request_date, "
                        + "total_amount, version, deleted) VALUES (?, 1, ?, ?, 'MANUAL', ?, 0, 0, FALSE)",
                id, docNo, status, LocalDate.now());
    }

    private void insertRequisitionItem(Long id, Long requisitionId, Long materialId, String quantity) {
        insertRequisitionItem(id, requisitionId, materialId, quantity, "0");
    }

    private void insertRequisitionItem(Long id, Long requisitionId, Long materialId, String quantity,
                                       String convertedQty) {
        jdbc.update("INSERT INTO pur_requisition_item (id, tenant_id, requisition_id, line_no, material_id, "
                        + "quantity, converted_qty, price, amount, status, version, deleted) "
                        + "VALUES (?, 1, ?, 1, ?, ?, ?, 1, ?, 'ENABLED', 0, FALSE)",
                id, requisitionId, materialId, new BigDecimal(quantity), new BigDecimal(convertedQty),
                new BigDecimal(quantity));
    }
}
