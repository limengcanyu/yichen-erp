package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.framework.config.TenantContext;
import com.yichen.purchase.dto.DeliveryAlertView;
import com.yichen.purchase.dto.PurchaseOrderRequest;
import com.yichen.purchase.entity.PurchaseOrder;
import com.yichen.purchase.service.PurchaseOrderService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M12-D 采购交期与到货逾期提醒。
 *
 * <p>交期本质是行级承诺（对标 SAP EINDT），头级只做冗余供筛选；
 * 逾期只算「已审批 + 还有未收数量」的单，草稿和收完的都不是问题。
 */
@SpringBootTest
@ActiveProfiles("test")
class PurchaseDeliveryTest {

    private static final Long MATERIAL = 880501L;
    private static final Long SUPPLIER = 880502L;

    @Autowired private PurchaseOrderService orderService;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseSupplierMapper supplierMapper;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("DELETE FROM purchase_order_item WHERE material_id = ?", MATERIAL);
        jdbc.update("DELETE FROM purchase_order WHERE supplier_id = ?", SUPPLIER);

        if (materialMapper.selectById(MATERIAL) == null) {
            BaseMaterial material = new BaseMaterial();
            material.setId(MATERIAL);
            material.setCode("DEL-MAT");
            material.setName("交期测试物料");
            material.setUnit("PCS");
            material.setPurchasePrice(new BigDecimal("2.00"));
            material.setLeadTimeDays(5);
            material.setStatus("ENABLED");
            material.setDeleted(false);
            materialMapper.insert(material);
        } else {
            jdbc.update("UPDATE base_material SET lead_time_days = 5 WHERE id = ?", MATERIAL);
        }
        if (supplierMapper.selectById(SUPPLIER) == null) {
            BaseSupplier supplier = new BaseSupplier();
            supplier.setId(SUPPLIER);
            supplier.setCode("DEL-SUP");
            supplier.setName("交期测试供应商");
            supplier.setStatus("ENABLED");
            supplier.setDeleted(false);
            supplierMapper.insert(supplier);
        }
    }

    @Test
    @DisplayName("交期回填：显式优先，否则订单日 + 物料提前期，头取最早")
    void deliveryDateBackfill() {
        PurchaseOrder order = orderService.create(request(new BigDecimal("10"), null,
                LocalDate.of(2026, 12, 16)));
        assertEquals(LocalDate.of(2026, 12, 21), jdbc.queryForObject(
                "SELECT delivery_date FROM purchase_order_item WHERE order_id = ?",
                LocalDate.class, order.getId()), "提前期 5 天要落到行交期");
        assertEquals(LocalDate.of(2026, 12, 21), jdbc.queryForObject(
                "SELECT delivery_date FROM purchase_order WHERE id = ?", LocalDate.class, order.getId()));

        // 显式交期以用户填的为准
        orderService.update(order.getId(), request(new BigDecimal("10"), LocalDate.of(2026, 12, 18),
                LocalDate.of(2026, 12, 16)));
        assertEquals(LocalDate.of(2026, 12, 18), jdbc.queryForObject(
                "SELECT delivery_date FROM purchase_order WHERE id = ?", LocalDate.class, order.getId()));
    }

    @Test
    @DisplayName("逾期筛选：已审批未收完才算；收满后自动退出")
    void overdueFilter() {
        LocalDate today = LocalDate.now();
        PurchaseOrder overdue = approvedOrder(new BigDecimal("10"));
        jdbc.update("UPDATE purchase_order SET delivery_date = ? WHERE id = ?", today.minusDays(1), overdue.getId());
        jdbc.update("UPDATE purchase_order_item SET received_qty = 2 WHERE order_id = ?", overdue.getId());

        List<PurchaseOrder> rows = orderService.page(1, 20, null, null,
                PurchaseOrderService.DELIVERY_OVERDUE, 7, null).getRecords();
        PurchaseOrder hit = rows.stream().filter(o -> o.getId().equals(overdue.getId())).findFirst().orElse(null);
        assertNotNull(hit, "交期昨天且有未收数量，应进入逾期列表");
        assertEquals(1, hit.getOverdueDays());
        assertEquals(0, new BigDecimal("8").compareTo(hit.getOpenQty()));

        // 收满后不再逾期
        jdbc.update("UPDATE purchase_order_item SET received_qty = quantity WHERE order_id = ?", overdue.getId());
        assertTrue(orderService.page(1, 20, null, null, PurchaseOrderService.DELIVERY_OVERDUE, 7, null)
                .getRecords().stream().noneMatch(o -> o.getId().equals(overdue.getId())), "收完的单不是逾期单");

        // 3 天后到期进 DUE_SOON；7 天后到期不进
        PurchaseOrder soon = approvedOrder(new BigDecimal("5"));
        jdbc.update("UPDATE purchase_order SET delivery_date = ? WHERE id = ?", today.plusDays(3), soon.getId());
        PurchaseOrder later = approvedOrder(new BigDecimal("5"));
        jdbc.update("UPDATE purchase_order SET delivery_date = ? WHERE id = ?", today.plusDays(9), later.getId());

        List<Long> dueSoonIds = orderService.page(1, 20, null, null,
                PurchaseOrderService.DELIVERY_DUE_SOON, 7, null).getRecords().stream().map(PurchaseOrder::getId).toList();
        assertTrue(dueSoonIds.contains(soon.getId()), "3 天后到期的单应进「即将到期」");
        assertFalse(dueSoonIds.contains(later.getId()), "9 天后到期的不在本周提醒内");
    }

    @Test
    @DisplayName("提醒接口：按行返回逾期/即将到期与未收数量，草稿与收满行不返回")
    void deliveryAlerts() {
        LocalDate today = LocalDate.now();
        PurchaseOrder overdue = approvedOrder(new BigDecimal("10"));
        jdbc.update("UPDATE purchase_order SET delivery_date = ? WHERE id = ?", today.minusDays(2), overdue.getId());
        jdbc.update("UPDATE purchase_order_item SET received_qty = 4 WHERE order_id = ?", overdue.getId());

        PurchaseOrder draft = orderService.create(request(new BigDecimal("6"), today.minusDays(5), today));
        assertEquals("DRAFT", draft.getStatus());

        List<DeliveryAlertView> alerts = orderService.deliveryAlerts(7);
        DeliveryAlertView view = alerts.stream()
                .filter(a -> a.getOrderId().equals(overdue.getId())).findFirst().orElse(null);
        assertNotNull(view);
        assertEquals(PurchaseOrderService.DELIVERY_OVERDUE, view.getAlertStatus());
        assertEquals(2, view.getDaysDiff());
        assertEquals("DEL-MAT", view.getMaterialCode());
        assertEquals(0, new BigDecimal("6").compareTo(view.getOpenQty()), "未收数量 = 10 − 4");
        assertTrue(alerts.stream().noneMatch(a -> a.getOrderId().equals(draft.getId())), "草稿单不提醒");
    }

    private PurchaseOrderRequest request(BigDecimal qty, LocalDate deliveryDate, LocalDate orderDate) {
        PurchaseOrderRequest req = new PurchaseOrderRequest();
        req.setSupplierId(SUPPLIER);
        req.setOrderDate(orderDate);
        req.setRemark("交期测试单");
        PurchaseOrderRequest.Item item = new PurchaseOrderRequest.Item();
        item.setMaterialId(MATERIAL);
        item.setQuantity(qty);
        item.setPrice(new BigDecimal("2"));
        item.setDeliveryDate(deliveryDate);
        req.setItems(List.of(item));
        return req;
    }

    /** 建单 → 提审 → 审批，供逾期筛选用 */
    private PurchaseOrder approvedOrder(BigDecimal qty) {
        PurchaseOrder order = orderService.create(request(qty, null, LocalDate.now()));
        orderService.submit(order.getId());
        orderService.approve(order.getId());
        return orderService.detail(order.getId()).getOrder();
    }
}
