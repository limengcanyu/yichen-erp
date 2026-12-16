package com.yichen;

import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.service.InventoryService;
import com.yichen.sales.dto.DeliveryRequest;
import com.yichen.sales.dto.SalesOrderRequest;
import com.yichen.sales.entity.SalesDelivery;
import com.yichen.sales.entity.SalesOrder;
import com.yichen.sales.entity.SalesOrderItem;
import com.yichen.sales.mapper.SalesOrderItemMapper;
import com.yichen.sales.service.SalesDeliveryService;
import com.yichen.sales.service.SalesOrderService;
import org.junit.jupiter.api.AfterEach;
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
 * 销售侧单据溯源（M12-J）：销售订单 → 出库单。
 *
 * 出库单头早已有 order_id（审核回写 delivered_qty 靠它），缺的是列表/详情展示与筛选；
 * 这里只证明「只读补口」正确，出库业务规则由 shell e2e 脚本覆盖。
 */
@SpringBootTest
@ActiveProfiles("test")
class SalesTraceabilityTest {

    private static final Long CUSTOMER = 880101L;
    private static final Long MATERIAL = 880102L;
    private static final Long WAREHOUSE = 880103L;

    @Autowired private SalesOrderService salesOrderService;
    @Autowired private SalesDeliveryService deliveryService;
    @Autowired private SalesOrderItemMapper orderItemMapper;
    @Autowired private BaseCustomerMapper customerMapper;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;
    @Autowired private InventoryService inventoryService;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("DELETE FROM sales_delivery_item WHERE delivery_id IN "
                + "(SELECT id FROM sales_delivery WHERE customer_id = ?)", CUSTOMER);
        jdbc.update("DELETE FROM sales_delivery WHERE customer_id = ?", CUSTOMER);
        jdbc.update("DELETE FROM sales_order_item WHERE order_id IN "
                + "(SELECT id FROM sales_order WHERE customer_id = ?)", CUSTOMER);
        jdbc.update("DELETE FROM sales_order WHERE customer_id = ?", CUSTOMER);
        jdbc.update("DELETE FROM inv_transaction WHERE material_id = ?", MATERIAL);
        jdbc.update("DELETE FROM inv_stock WHERE material_id = ?", MATERIAL);
        seed();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("M12-J 出库单列表/详情回填来源销售订单号，可按订单号筛选，查不到返回空页")
    void deliveryListShowsSourceOrder() {
        SalesOrder order = approvedOrder("10");
        SalesDelivery first = newDelivery(order, "4");
        SalesDelivery second = newDelivery(order, "6");

        List<SalesDelivery> rows = deliveryService.page(1, 20, null, null, null).getRecords();
        SalesDelivery hit = rows.stream().filter(r -> r.getId().equals(first.getId())).findFirst().orElse(null);
        assertNotNull(hit, "新建的出库单应在列表里");
        assertEquals(order.getDocNo(), hit.getOrderNo(), "列表要回填来源销售订单号");
        assertEquals(order.getDocNo(), deliveryService.detail(second.getId()).getDelivery().getOrderNo(),
                "详情也要带来源订单号");

        List<Long> byOrder = deliveryService.page(1, 20, null, null, order.getDocNo()).getRecords()
                .stream().map(SalesDelivery::getId).toList();
        assertTrue(byOrder.contains(first.getId()) && byOrder.contains(second.getId()),
                "一张订单分批出库的两张单都要能按订单号筛到");

        assertTrue(deliveryService.page(1, 20, null, null, "SO-不存在").getRecords().isEmpty(),
                "订单号查不到时返回空页，不能退化成不筛");
    }

    // ---------------- 夹具 ----------------

    private void seed() {
        if (customerMapper.selectById(CUSTOMER) == null) {
            BaseCustomer customer = new BaseCustomer();
            customer.setId(CUSTOMER);
            customer.setCode("SALES-TRACE-CUS");
            customer.setName("销售溯源测试客户");
            customer.setStatus("ENABLED");
            customer.setDeleted(false);
            customerMapper.insert(customer);
        }
        if (materialMapper.selectById(MATERIAL) == null) {
            BaseMaterial material = new BaseMaterial();
            material.setId(MATERIAL);
            material.setCode("SALES-TRACE-MAT");
            material.setName("销售溯源测试物料");
            material.setUnit("PCS");
            material.setStatus("ENABLED");
            material.setDeleted(false);
            materialMapper.insert(material);
        }
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse warehouse = new BaseWarehouse();
            warehouse.setId(WAREHOUSE);
            warehouse.setCode("SALES-TRACE-WH");
            warehouse.setName("销售溯源测试仓");
            warehouse.setStatus("ENABLED");
            warehouse.setDeleted(false);
            warehouseMapper.insert(warehouse);
        }
        // 出库要扣库存，先备料，避免库存不足把测试挡在业务规则上
        if (inventoryService.getStock(MATERIAL, WAREHOUSE) == null) {
            inventoryService.increase(MATERIAL, WAREHOUSE, new BigDecimal("100"), new BigDecimal("5"),
                    "PUR_IN", "SALES-TRACE", 1L, "SALES-TRACE-INIT");
        }
    }

    private SalesOrder approvedOrder(String qty) {
        SalesOrderRequest req = new SalesOrderRequest();
        req.setCustomerId(CUSTOMER);
        req.setOrderDate(LocalDate.now());
        SalesOrderRequest.Item item = new SalesOrderRequest.Item();
        item.setMaterialId(MATERIAL);
        item.setQuantity(new BigDecimal(qty));
        item.setPrice(new BigDecimal("10"));
        req.setItems(List.of(item));
        SalesOrder order = salesOrderService.create(req);
        salesOrderService.submit(order.getId());
        salesOrderService.approve(order.getId());
        return salesOrderService.detail(order.getId()).getOrder();
    }

    private SalesOrderItem firstItem(Long orderId) {
        return orderItemMapper.selectList(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<SalesOrderItem>()
                        .eq(SalesOrderItem::getOrderId, orderId))
                .get(0);
    }

    private SalesDelivery newDelivery(SalesOrder order, String qty) {
        DeliveryRequest req = new DeliveryRequest();
        req.setOrderId(order.getId());
        req.setWarehouseId(WAREHOUSE);
        req.setDeliveryDate(LocalDate.now());
        DeliveryRequest.Item item = new DeliveryRequest.Item();
        item.setOrderItemId(firstItem(order.getId()).getId());
        item.setQuantity(new BigDecimal(qty));
        req.setItems(List.of(item));
        SalesDelivery delivery = deliveryService.create(req);
        deliveryService.approve(delivery.getId());
        return delivery;
    }
}
