package com.yichen;

import com.yichen.framework.config.TenantContext;
import com.yichen.openapi.dto.OpenPage;
import com.yichen.openapi.dto.OpenSalesItemView;
import com.yichen.openapi.service.OpenApiQueryService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M24-A 待交销售订单行：MRP 毛需求的需求源。
 *
 * <p>口径：只回已审核订单里未交量 > 0 的行；需求日取行交期，为空退回订单日期并置 dateFallback。
 * 用 jdbc 直接造单据（本类只验读取口径，状态机由 {@link SalesOrderDeliveryDateTest} 覆盖）。
 */
class OpenApiSalesItemsTest extends PostgresIntegrationTest {

    private static final Long CUSTOMER = 880701L;
    private static final Long MATERIAL_A = 880702L;
    private static final Long MATERIAL_B = 880703L;

    @Autowired private OpenApiQueryService queryService;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("DELETE FROM sales_order_item WHERE order_id IN "
                + "(SELECT id FROM sales_order WHERE customer_id = ?)", CUSTOMER);
        jdbc.update("DELETE FROM sales_order WHERE customer_id = ?", CUSTOMER);
        jdbc.update("DELETE FROM base_customer WHERE id = ?", CUSTOMER);
        jdbc.update("DELETE FROM base_material WHERE id IN (?,?)", MATERIAL_A, MATERIAL_B);
        seed();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("只回已审核且未交完的行：草稿、已交完、已关闭订单都不产生需求")
    void returnsOnlyApprovedOpenItems() {
        // 已审核：A 订 10 交 4 → 未交 6；B 订 5 交 5 → 已交完，不算
        long open = order(8808001L, "SO-MRP-001", "APPROVED", "2026-12-20");
        item(8808101L, open, MATERIAL_A, "10", "4", "2026-12-20");
        item(8808102L, open, MATERIAL_B, "5", "5", "2026-12-20");
        // 草稿订单不算
        long draft = order(8808002L, "SO-MRP-002", "DRAFT", "2026-12-21");
        item(8808103L, draft, MATERIAL_A, "99", "0", "2026-12-21");
        // 已关闭订单不算
        long closed = order(8808003L, "SO-MRP-003", "CLOSED", "2026-12-22");
        item(8808104L, closed, MATERIAL_A, "88", "0", "2026-12-22");

        OpenPage<OpenSalesItemView> page = queryService.openSalesItems(1, 50, null, null);

        assertEquals(1, page.getRecords().size(), "只有一条未交行，实际=" + page.getRecords().size());
        OpenSalesItemView v = page.getRecords().get(0);
        assertEquals("SO-MRP-001", v.getOrderNo());
        assertEquals(0, new BigDecimal("6").compareTo(v.getOpenQty()), "未交量 = 订 10 - 交 4");
        assertEquals("MAT-MRP-A", v.getMaterialCode(), "要带上物料编码供 MES 对齐");
        assertEquals("MRP测试客户", v.getCustomerName());
        assertFalse(v.getDateFallback(), "行交期有值时不该标兜底");
    }

    @Test
    @DisplayName("交期区间筛选：区间外的行不返回，边界日包含")
    void filtersByDeliveryWindow() {
        long o = order(8808010L, "SO-MRP-010", "APPROVED", "2026-12-01");
        item(8808110L, o, MATERIAL_A, "1", "0", "2026-12-18");
        item(8808111L, o, MATERIAL_B, "2", "0", "2026-12-31");

        OpenPage<OpenSalesItemView> hit = queryService.openSalesItems(1, 50,
                LocalDate.of(2026, 12, 18), LocalDate.of(2026, 12, 18));
        assertEquals(1, hit.getRecords().size(), "只回落在 12-18 的那一行");
        assertEquals(0, new BigDecimal("1").compareTo(hit.getRecords().get(0).getOpenQty()));

        OpenPage<OpenSalesItemView> all = queryService.openSalesItems(1, 50,
                LocalDate.of(2026, 12, 18), LocalDate.of(2026, 12, 31));
        assertEquals(2, all.getRecords().size(), "两端都含");
    }

    @Test
    @DisplayName("行交期为空：退回订单日期并置 dateFallback=true，不能被过滤掉")
    void fallsBackToOrderDate() {
        long o = order(8808020L, "SO-MRP-020", "APPROVED", "2026-12-15");
        item(8808120L, o, MATERIAL_A, "3", "0", null);

        OpenPage<OpenSalesItemView> page = queryService.openSalesItems(1, 50,
                LocalDate.of(2026, 12, 15), LocalDate.of(2026, 12, 15));
        assertEquals(1, page.getRecords().size(), "空交期要按订单日期落进窗口");
        OpenSalesItemView v = page.getRecords().get(0);
        assertEquals(LocalDate.of(2026, 12, 15), v.getDeliveryDate());
        assertTrue(v.getDateFallback(), "必须标记「交期是兜底来的」");
    }

    @Test
    @DisplayName("分页：total 是全集，records 按页切片")
    void paginates() {
        long o = order(8808030L, "SO-MRP-030", "APPROVED", "2026-12-10");
        item(8808130L, o, MATERIAL_A, "1", "0", "2026-12-10");
        item(8808131L, o, MATERIAL_B, "2", "0", "2026-12-11");

        OpenPage<OpenSalesItemView> first = queryService.openSalesItems(1, 1, null, null);
        assertEquals(2, first.getTotal(), "total 必须是全集");
        assertEquals(1, first.getRecords().size());
        OpenPage<OpenSalesItemView> second = queryService.openSalesItems(2, 1, null, null);
        assertEquals(1, second.getRecords().size());
        assertNotEquals(first.getRecords().get(0).getItemId(), second.getRecords().get(0).getItemId());
    }

    // ---------------- 夹具 ----------------

    private void seed() {
        jdbc.update("INSERT INTO base_customer (id, tenant_id, code, name, status, deleted) "
                + "VALUES (?,1,'MRP-CUS','MRP测试客户','ENABLED',FALSE)", CUSTOMER);
        jdbc.update("INSERT INTO base_material (id, tenant_id, code, name, unit, status, deleted) "
                + "VALUES (?,1,'MAT-MRP-A','MRP物料A','PCS','ENABLED',FALSE)", MATERIAL_A);
        jdbc.update("INSERT INTO base_material (id, tenant_id, code, name, unit, status, deleted) "
                + "VALUES (?,1,'MAT-MRP-B','MRP物料B','PCS','ENABLED',FALSE)", MATERIAL_B);
    }

    private long order(long id, String docNo, String status, String orderDate) {
        jdbc.update("INSERT INTO sales_order (id, tenant_id, doc_no, customer_id, order_date, total_amount, status, deleted) "
                + "VALUES (?,1,?,?,CAST(? AS DATE),0,?,FALSE)", id, docNo, CUSTOMER, orderDate, status);
        return id;
    }

    private void item(long id, long orderId, long materialId, String qty, String delivered, String deliveryDate) {
        jdbc.update("INSERT INTO sales_order_item (id, tenant_id, order_id, material_id, quantity, price, amount, "
                        + "delivered_qty, delivery_date, row_status, status, deleted) "
                        + "VALUES (?,1,?,?,CAST(? AS NUMERIC),10,0,CAST(? AS NUMERIC),CAST(? AS DATE), 'NORMAL','ENABLED',FALSE)",
                id, orderId, materialId, qty, delivered, deliveryDate);
    }
}
