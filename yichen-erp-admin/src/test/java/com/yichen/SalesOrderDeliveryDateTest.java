package com.yichen;

import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.framework.config.TenantContext;
import com.yichen.sales.dto.SalesOrderRequest;
import com.yichen.sales.entity.SalesOrder;
import com.yichen.sales.entity.SalesOrderItem;
import com.yichen.sales.mapper.SalesOrderItemMapper;
import com.yichen.sales.service.SalesOrderService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M24-A 销售订单交期：行级真值 + 头级冗余（对标 SAP 销售订单行 EDATU、采购 M12-D 同构）。
 *
 * <p>三条硬口径：行交期留空落订单日期；头交期 = 行最早，只能由 service 重算；改行交期后头跟着变。
 */
class SalesOrderDeliveryDateTest extends PostgresIntegrationTest {

    private static final Long CUSTOMER = 880901L;
    private static final Long MATERIAL_A = 880902L;
    private static final Long MATERIAL_B = 880903L;

    @Autowired private SalesOrderService orderService;
    @Autowired private SalesOrderItemMapper itemMapper;
    @Autowired private BaseCustomerMapper customerMapper;
    @Autowired private BaseMaterialMapper materialMapper;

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
    @DisplayName("行交期留空：落订单日期，头冗余同值（MRP 不能遇到没有需求日的行）")
    void blankLineDateFallsBackToOrderDate() {
        LocalDate orderDate = LocalDate.of(2026, 12, 19);
        SalesOrder order = orderService.create(request(orderDate,
                line(MATERIAL_A, "10", null)));

        SalesOrderItem item = itemsOf(order.getId()).get(0);
        assertEquals(orderDate, item.getDeliveryDate(), "行交期应退回订单日期");
        assertEquals(orderDate, order.getDeliveryDate(), "头冗余取行最早");
    }

    @Test
    @DisplayName("多行不同交期：头冗余取最早，真值仍在各行")
    void headerTakesEarliestLineDate() {
        LocalDate orderDate = LocalDate.of(2026, 12, 19);
        SalesOrder order = orderService.create(request(orderDate,
                line(MATERIAL_A, "10", LocalDate.of(2026, 12, 28)),
                line(MATERIAL_B, "5", LocalDate.of(2026, 12, 22))));

        assertEquals(LocalDate.of(2026, 12, 22), order.getDeliveryDate(), "头取最早交期");
        List<SalesOrderItem> items = itemsOf(order.getId());
        assertEquals(LocalDate.of(2026, 12, 28), items.get(0).getDeliveryDate(), "行真值不被头改写");
        assertEquals(LocalDate.of(2026, 12, 22), items.get(1).getDeliveryDate());
    }

    @Test
    @DisplayName("改行交期：头冗余跟着重算（禁止只管行、留下自相矛盾的头）")
    void updatesHeaderWhenLineDateChanges() {
        LocalDate orderDate = LocalDate.of(2026, 12, 19);
        SalesOrder order = orderService.create(request(orderDate,
                line(MATERIAL_A, "10", LocalDate.of(2026, 12, 25))));
        assertEquals(LocalDate.of(2026, 12, 25), order.getDeliveryDate());

        SalesOrderRequest update = request(orderDate,
                line(MATERIAL_A, "10", LocalDate.of(2026, 12, 21)));
        SalesOrder reloaded = orderService.update(order.getId(), update).getOrder();

        assertEquals(LocalDate.of(2026, 12, 21), reloaded.getDeliveryDate(),
                "改成 12-21 后头不能还停在 12-25");
    }

    // ---------------- 夹具 ----------------

    private void seed() {
        BaseCustomer customer = new BaseCustomer();
        customer.setId(CUSTOMER);
        customer.setCode("MRP-DD-CUS");
        customer.setName("交期测试客户");
        customer.setStatus("ENABLED");
        customer.setDeleted(false);
        customerMapper.insert(customer);

        for (Long id : List.of(MATERIAL_A, MATERIAL_B)) {
            BaseMaterial material = new BaseMaterial();
            material.setId(id);
            material.setCode("MRP-DD-MAT-" + id);
            material.setName("交期测试物料" + id);
            material.setUnit("PCS");
            material.setStatus("ENABLED");
            material.setDeleted(false);
            materialMapper.insert(material);
        }
    }

    private SalesOrderRequest request(LocalDate orderDate, SalesOrderRequest.Item... items) {
        SalesOrderRequest req = new SalesOrderRequest();
        req.setCustomerId(CUSTOMER);
        req.setOrderDate(orderDate);
        req.setItems(List.of(items));
        return req;
    }

    private SalesOrderRequest.Item line(Long materialId, String qty, LocalDate deliveryDate) {
        SalesOrderRequest.Item item = new SalesOrderRequest.Item();
        item.setMaterialId(materialId);
        item.setQuantity(new BigDecimal(qty));
        item.setPrice(new BigDecimal("10"));
        item.setDeliveryDate(deliveryDate);
        return item;
    }

    private List<SalesOrderItem> itemsOf(Long orderId) {
        return itemMapper.selectList(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<SalesOrderItem>()
                .eq(SalesOrderItem::getOrderId, orderId)
                .orderByAsc(SalesOrderItem::getId));
    }
}
