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
 * M49-B：零售价销售出库（赠品 / 样品 / 零价补发）。
 *
 * <p>缺陷现场：成本分录照记（6401 / 1405），但收入为 0 时仍然调用
 * {@code ArapService.ensureReceivable(amount=0)}，后者以「应收客户或金额无效」10001
 * 把整单审核回滚——售价 0 的出库永远审核不过。
 *
 * <p>修正口径：**凭证照记（成本必须结转），应收按 0 跳过**。0 元应收既还不了款，
 * 也会在账龄表里长期挂零，与坑 45「0 金额不要塞给下游」同一原则。
 */
class ZeroPriceDeliveryTest extends PostgresIntegrationTest {

    private static final Long CUSTOMER = 880201L;
    private static final Long MATERIAL = 880202L;
    private static final Long WAREHOUSE = 880203L;

    @Autowired private SalesOrderService salesOrderService;
    @Autowired private SalesDeliveryService deliveryService;
    @Autowired private SalesOrderItemMapper orderItemMapper;
    @Autowired private BaseCustomerMapper customerMapper;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;
    @Autowired private InventoryService inventoryService;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("DELETE FROM sales_delivery_item WHERE delivery_id IN "
                + "(SELECT id FROM sales_delivery WHERE customer_id = ?)", CUSTOMER);
        jdbc.update("DELETE FROM sales_delivery WHERE customer_id = ?", CUSTOMER);
        jdbc.update("DELETE FROM sales_order_item WHERE order_id IN "
                + "(SELECT id FROM sales_order WHERE customer_id = ?)", CUSTOMER);
        jdbc.update("DELETE FROM sales_order WHERE customer_id = ?", CUSTOMER);
        jdbc.update("DELETE FROM fin_receivable WHERE customer_id = ?", CUSTOMER);
        jdbc.update("DELETE FROM inv_transaction WHERE material_id = ?", MATERIAL);
        jdbc.update("DELETE FROM inv_stock WHERE material_id = ?", MATERIAL);
        seed();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("售价 0、成本 5：出库能审核通过，只记成本分录，不生成 0 元应收")
    void zeroPriceDeliveryPostsCostOnly() {
        SalesOrder order = approvedOrder("4", "0");
        SalesDelivery delivery = newDelivery(order, "4");

        deliveryService.approve(delivery.getId());

        assertEquals("APPROVED", jdbc.queryForObject(
                "SELECT status FROM sales_delivery WHERE id = ?", String.class, delivery.getId()),
                "零售价出库必须能审核通过（修复前这里抛 10001 整单回滚）");

        // 成本必须结转：借 6401 / 贷 1405，各 4 × 5 = 20
        assertEquals(0, new BigDecimal("20.0000").compareTo(jdbc.queryForObject(
                "SELECT COALESCE(SUM(l.debit_amount),0) FROM fin_voucher_line l JOIN fin_voucher v ON v.id = l.voucher_id "
                        + "WHERE v.biz_type = 'SALES_DELIVERY' AND v.biz_id = ? AND l.subject_code = '6401'",
                BigDecimal.class, delivery.getId())), "成本分录必须照记");
        assertEquals(0, new BigDecimal("20.0000").compareTo(jdbc.queryForObject(
                "SELECT COALESCE(SUM(l.credit_amount),0) FROM fin_voucher_line l JOIN fin_voucher v ON v.id = l.voucher_id "
                        + "WHERE v.biz_type = 'SALES_DELIVERY' AND v.biz_id = ? AND l.subject_code = '1405'",
                BigDecimal.class, delivery.getId())), "存货贷方必须与成本借贷平衡");
        // 收入为 0：不应出现 1122 / 6001 的行
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM fin_voucher_line l JOIN fin_voucher v ON v.id = l.voucher_id "
                        + "WHERE v.biz_type = 'SALES_DELIVERY' AND v.biz_id = ? AND l.subject_code IN ('1122','6001')",
                Integer.class, delivery.getId()), "0 收入不应生成应收/收入分录");
        // 应收：一张都不该有
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM fin_receivable WHERE biz_type = 'SALES_DELIVERY' AND biz_id = ?",
                Integer.class, delivery.getId()), "0 元应收会把账龄表长期挂零，必须跳过");

        // 库存照减
        assertEquals(0, new BigDecimal("96").compareTo(
                inventoryService.getStock(MATERIAL, WAREHOUSE).getQuantity()), "库存必须真的扣掉 4");
    }

    @Test
    @DisplayName("售价 10、成本 5：既有路径不变——收入 + 成本两组分录 + 应收按期生成")
    void paidDeliveryStillGeneratesReceivable() {
        SalesOrder order = approvedOrder("2", "10");
        SalesDelivery delivery = newDelivery(order, "2");

        deliveryService.approve(delivery.getId());

        assertEquals(0, new BigDecimal("20.0000").compareTo(jdbc.queryForObject(
                "SELECT amount FROM fin_receivable WHERE biz_type = 'SALES_DELIVERY' AND biz_id = ?",
                BigDecimal.class, delivery.getId())), "正常出库的应收金额 = 2 × 10");
        assertNotNull(jdbc.queryForObject(
                "SELECT due_date FROM fin_receivable WHERE biz_type = 'SALES_DELIVERY' AND biz_id = ?",
                LocalDate.class, delivery.getId()), "应收到期日按客户账期生成，不能为空");
        // 两组分录各自平衡：借 1122 20 / 贷 6001 20 / 借 6401 10 / 贷 1405 10
        assertEquals(0, new BigDecimal("30.0000").compareTo(jdbc.queryForObject(
                "SELECT total_debit FROM fin_voucher WHERE biz_type = 'SALES_DELIVERY' AND biz_id = ?",
                BigDecimal.class, delivery.getId())), "凭证借方合计 = 收入 20 + 成本 10");
    }

    // ---------------- 夹具 ----------------

    private void seed() {
        if (customerMapper.selectById(CUSTOMER) == null) {
            BaseCustomer customer = new BaseCustomer();
            customer.setId(CUSTOMER);
            customer.setCode("ZERO-PRICE-CUS");
            customer.setName("零售价测试客户");
            customer.setStatus("ENABLED");
            customer.setDeleted(false);
            customer.setCreditDays(30);
            customerMapper.insert(customer);
        }
        if (materialMapper.selectById(MATERIAL) == null) {
            BaseMaterial material = new BaseMaterial();
            material.setId(MATERIAL);
            material.setCode("ZERO-PRICE-MAT");
            material.setName("零售价测试物料");
            material.setUnit("PCS");
            material.setStatus("ENABLED");
            material.setDeleted(false);
            materialMapper.insert(material);
        }
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse warehouse = new BaseWarehouse();
            warehouse.setId(WAREHOUSE);
            warehouse.setCode("ZERO-PRICE-WH");
            warehouse.setName("零售价测试仓");
            warehouse.setStatus("ENABLED");
            warehouse.setDeleted(false);
            warehouseMapper.insert(warehouse);
        }
        // 成本单价 5：零售价时成本必须照结转，靠它与收入 0 形成「只有一组分录」
        inventoryService.increase(MATERIAL, WAREHOUSE, new BigDecimal("100"), new BigDecimal("5"),
                "PUR_IN", "ZERO-PRICE", 1L, "ZERO-PRICE-INIT");
    }

    private SalesOrder approvedOrder(String qty, String price) {
        SalesOrderRequest req = new SalesOrderRequest();
        req.setCustomerId(CUSTOMER);
        req.setOrderDate(LocalDate.now());
        SalesOrderRequest.Item item = new SalesOrderRequest.Item();
        item.setMaterialId(MATERIAL);
        item.setQuantity(new BigDecimal(qty));
        item.setPrice(new BigDecimal(price));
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
        return delivery;
    }
}
