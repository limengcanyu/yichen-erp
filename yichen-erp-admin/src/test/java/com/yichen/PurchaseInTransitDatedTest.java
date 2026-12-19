package com.yichen;

import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.framework.config.TenantContext;
import com.yichen.openapi.dto.PurchaseInTransitBucketView;
import com.yichen.openapi.dto.PurchaseInTransitView;
import com.yichen.openapi.service.OpenApiQueryService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M24-F 采购在途按到货日分档。
 *
 * <p>核心不变量：**Σ 分档量 == 汇总在途**（两个接口共用同一段取数，这条断言是护栏不是实现手段）。
 * 夹具用 jdbc 直接造单据，走不到状态机——状态机由 {@link PurchaseRequisitionTest} 覆盖。
 */
class PurchaseInTransitDatedTest extends PostgresIntegrationTest {

    private static final Long MATERIAL_A = 881401L;
    private static final Long MATERIAL_B = 881402L;
    private static final Long MATERIAL_C = 881403L;
    private static final Long SUPPLIER = 881404L;
    private static final LocalDate D1 = LocalDate.of(2099, 1, 10);
    private static final LocalDate D2 = LocalDate.of(2099, 1, 20);

    @Autowired private OpenApiQueryService queryService;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("DELETE FROM purchase_order_item WHERE material_id IN (?,?,?)", MATERIAL_A, MATERIAL_B, MATERIAL_C);
        jdbc.update("DELETE FROM purchase_order WHERE supplier_id = ?", SUPPLIER);
        jdbc.update("DELETE FROM pur_requisition_item WHERE material_id IN (?,?,?)", MATERIAL_A, MATERIAL_B, MATERIAL_C);
        jdbc.update("DELETE FROM pur_requisition WHERE doc_no LIKE 'PR-DATED%'");
    }

    @Test
    @DisplayName("两个交期分两个桶，Σ 分档量等于汇总在途")
    void splitsByDeliveryDateAndSumsToSummary() {
        insertOrder(8814101L, "PO-DATED-001", "APPROVED");
        insertOrderItem(8814201L, 8814101L, MATERIAL_A, "300", "0", D1);
        insertOrderItem(8814202L, 8814101L, MATERIAL_A, "200", "0", D2);

        List<PurchaseInTransitBucketView> buckets = queryService.purchaseInTransitDated(List.of(MATERIAL_A));

        assertEquals(2, buckets.size(), "两个交期两行，实际=" + describe(buckets));
        Map<LocalDate, BigDecimal> byDate = toQtyMap(buckets);
        assertEquals(0, new BigDecimal("300").compareTo(byDate.get(D1)), "D1 桶");
        assertEquals(0, new BigDecimal("200").compareTo(byDate.get(D2)), "D2 桶");

        BigDecimal bucketSum = buckets.stream().map(PurchaseInTransitBucketView::getQty)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal summary = queryService.purchaseInTransit(List.of(MATERIAL_A)).get(0).getInTransitQty();
        assertEquals(0, summary.compareTo(bucketSum), "Σ 分档 " + bucketSum + " 必须等于汇总 " + summary);
    }

    @Test
    @DisplayName("部分收货后差额仍按原交期分桶（按行交期近似，不做收货计划行）")
    void partiallyReceivedKeepsOriginalDate() {
        insertOrder(8814102L, "PO-DATED-002", "APPROVED");
        insertOrderItem(8814203L, 8814102L, MATERIAL_A, "414", "100", D1);

        List<PurchaseInTransitBucketView> buckets = queryService.purchaseInTransitDated(List.of(MATERIAL_A));

        assertEquals(1, buckets.size());
        assertEquals(D1, buckets.get(0).getDueDate());
        assertEquals(0, new BigDecimal("314").compareTo(buckets.get(0).getQty()),
                "未收差额按原交期，实际=" + buckets.get(0).getQty());
        assertEquals(0, new BigDecimal("314").compareTo(buckets.get(0).getPurchaseOrderQty()));
        assertEquals(0, BigDecimal.ZERO.compareTo(buckets.get(0).getRequisitionQty()));
    }

    @Test
    @DisplayName("PR 带交期进对应桶，converted_qty 扣减生效（已转部分不重复计）")
    void requisitionWithDateAndConvertedQty() {
        insertRequisition(8814301L, "PR-DATED-001", "APPROVED");
        insertRequisitionItem(8814401L, 8814301L, MATERIAL_A, "84", "37", D2);

        List<PurchaseInTransitBucketView> buckets = queryService.purchaseInTransitDated(List.of(MATERIAL_A));

        assertEquals(1, buckets.size());
        assertEquals(D2, buckets.get(0).getDueDate());
        assertEquals(0, new BigDecimal("47").compareTo(buckets.get(0).getRequisitionQty()),
                "只算未转剩余 84-37，实际=" + buckets.get(0).getRequisitionQty());
        assertEquals(0, BigDecimal.ZERO.compareTo(buckets.get(0).getPurchaseOrderQty()));
    }

    @Test
    @DisplayName("同物料无交期与有交期并存：分别落 null 桶与日期桶，且 PO/PR 同日合并成一行")
    void undatedAndDatedCoexistAndSameDayMerges() {
        insertOrder(8814103L, "PO-DATED-003", "APPROVED");
        insertOrderItem(8814204L, 8814103L, MATERIAL_A, "100", "0", null);
        insertOrderItem(8814205L, 8814103L, MATERIAL_A, "60", "0", D1);
        insertRequisition(8814302L, "PR-DATED-002", "SUBMITTED");
        insertRequisitionItem(8814402L, 8814302L, MATERIAL_A, "40", "0", D1);

        List<PurchaseInTransitBucketView> buckets = queryService.purchaseInTransitDated(List.of(MATERIAL_A));

        assertEquals(2, buckets.size(), "D1（PO+PR 合并）+ 无交期，实际=" + describe(buckets));
        Map<LocalDate, BigDecimal> byDate = toQtyMap(buckets);
        assertEquals(0, new BigDecimal("100").compareTo(byDate.get(null)), "无交期桶");
        assertEquals(0, new BigDecimal("100").compareTo(byDate.get(D1)), "同日合并 = 60 PO + 40 PR");
        PurchaseInTransitBucketView merged = buckets.stream()
                .filter(b -> D1.equals(b.getDueDate())).findFirst().orElseThrow();
        assertEquals(0, new BigDecimal("60").compareTo(merged.getPurchaseOrderQty()));
        assertEquals(0, new BigDecimal("40").compareTo(merged.getRequisitionQty()));
    }

    @Test
    @DisplayName("只回有在途的桶，已收满的物料不补空行")
    void omitsMaterialsWithoutInTransit() {
        insertOrder(8814104L, "PO-DATED-004", "APPROVED");
        insertOrderItem(8814206L, 8814104L, MATERIAL_B, "5", "5", D1);

        assertTrue(queryService.purchaseInTransitDated(List.of(MATERIAL_B)).isEmpty());
        assertTrue(queryService.purchaseInTransitDated(List.of()).isEmpty());
        assertTrue(queryService.purchaseInTransitDated(null).isEmpty());
    }

    @Test
    @DisplayName("桶数超 500 抛 10001，不截断也不静默合并")
    void rejectsTooManyBuckets() {
        insertOrder(8814105L, "PO-DATED-005", "APPROVED");
        for (int i = 0; i <= 500; i++) {
            insertOrderItem(8814500L + i, 8814105L, MATERIAL_C, "1", "0", D1.plusDays(i));
        }

        BusinessException ex = assertThrows(BusinessException.class,
                () -> queryService.purchaseInTransitDated(List.of(MATERIAL_C)));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("在途日期桶过多"), "实际=" + ex.getMessage());
    }

    private static Map<LocalDate, BigDecimal> toQtyMap(List<PurchaseInTransitBucketView> buckets) {
        Map<LocalDate, BigDecimal> map = new TreeMap<>(java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder()));
        buckets.forEach(b -> map.put(b.getDueDate(), b.getQty()));
        return map;
    }

    private static String describe(List<PurchaseInTransitBucketView> buckets) {
        return buckets.stream()
                .map(b -> String.valueOf(b.getDueDate()) + "=" + b.getQty())
                .collect(Collectors.toList()).toString();
    }

    private void insertOrder(Long id, String docNo, String status) {
        jdbc.update("INSERT INTO purchase_order (id, tenant_id, doc_no, supplier_id, order_date, total_amount, "
                        + "status, version, deleted) VALUES (?, 1, ?, ?, ?, 0, ?, 0, FALSE)",
                id, docNo, SUPPLIER, LocalDate.now(), status);
    }

    private void insertOrderItem(Long id, Long orderId, Long materialId, String quantity, String receivedQty,
                                 LocalDate deliveryDate) {
        jdbc.update("INSERT INTO purchase_order_item (id, tenant_id, order_id, material_id, quantity, price, amount, "
                        + "received_qty, delivery_date, status, version, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, 1, ?, ?, ?, 'ENABLED', 0, FALSE)",
                id, orderId, materialId, new BigDecimal(quantity), new BigDecimal(quantity),
                new BigDecimal(receivedQty), deliveryDate);
    }

    private void insertRequisition(Long id, String docNo, String status) {
        jdbc.update("INSERT INTO pur_requisition (id, tenant_id, doc_no, status, source_type, request_date, "
                        + "total_amount, version, deleted) VALUES (?, 1, ?, ?, 'MANUAL', ?, 0, 0, FALSE)",
                id, docNo, status, LocalDate.now());
    }

    private void insertRequisitionItem(Long id, Long requisitionId, Long materialId, String quantity,
                                       String convertedQty, LocalDate deliveryDate) {
        jdbc.update("INSERT INTO pur_requisition_item (id, tenant_id, requisition_id, line_no, material_id, "
                        + "quantity, converted_qty, delivery_date, price, amount, status, version, deleted) "
                        + "VALUES (?, 1, ?, 1, ?, ?, ?, ?, 1, ?, 'ENABLED', 0, FALSE)",
                id, requisitionId, materialId, new BigDecimal(quantity), new BigDecimal(convertedQty),
                deliveryDate, new BigDecimal(quantity));
    }
}
