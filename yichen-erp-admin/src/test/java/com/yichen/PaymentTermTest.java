package com.yichen;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.entity.FinPayable;
import com.yichen.finance.entity.FinReceivable;
import com.yichen.finance.mapper.FinPayableMapper;
import com.yichen.finance.mapper.FinReceivableMapper;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.service.InventoryService;
import com.yichen.purchase.dto.PurchaseOrderRequest;
import com.yichen.purchase.dto.ReceiveRequest;
import com.yichen.purchase.entity.PurchaseOrder;
import com.yichen.purchase.entity.PurchaseOrderItem;
import com.yichen.purchase.entity.PurchaseReceive;
import com.yichen.purchase.mapper.PurchaseOrderItemMapper;
import com.yichen.purchase.service.PurchaseOrderService;
import com.yichen.purchase.service.PurchaseReceiveService;
import com.yichen.finance.dto.AgingPartnerRow;
import com.yichen.finance.dto.AgingSummary;
import com.yichen.finance.service.AgingService;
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
 * M38 往来账期：应收/应付的到期日由账期算出，而不是硬编码 +30 天。
 *
 * <p>背景：账龄表早就存在且能跑，但 {@code due_date} 一直被两处 {@code plusDays(30)} 写死，
 * 导致客户真实账期无法表达、逾期恒为 0。（M50 把账龄表迁到财务模块 {@code AgingService}，
 * 分档口径也从「按逾期天数」改为「按账龄天数」，所以本类最后一例断言的是逾期天数而非档位。）
 *
 * <p>本类锁三件事：解析优先级（订单 &gt; 往来方 &gt; 30）、0 是合法的「现结」、
 * 以及账期能一路传导到账龄分档（最后一例是验收锚点）。
 */
class PaymentTermTest extends PostgresIntegrationTest {

    private static final Long CUSTOMER = 881301L;
    private static final Long SUPPLIER = 881302L;
    private static final Long MATERIAL = 881303L;
    /** 采购入库用独立物料，避免与销售出库互相干扰库存 */
    private static final Long MATERIAL_PUR = 881304L;
    private static final Long WAREHOUSE = 881305L;

    @Autowired private SalesOrderService salesOrderService;
    @Autowired private SalesDeliveryService deliveryService;
    @Autowired private PurchaseOrderService purchaseOrderService;
    @Autowired private PurchaseReceiveService receiveService;
    @Autowired private AgingService agingService;
    @Autowired private BaseCustomerMapper customerMapper;
    @Autowired private BaseSupplierMapper supplierMapper;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;
    @Autowired private InventoryService inventoryService;
    @Autowired private FinReceivableMapper receivableMapper;
    @Autowired private FinPayableMapper payableMapper;
    @Autowired private SalesOrderItemMapper salesOrderItemMapper;
    @Autowired private PurchaseOrderItemMapper purchaseOrderItemMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("DELETE FROM sales_delivery_item WHERE delivery_id IN "
                + "(SELECT id FROM sales_delivery WHERE customer_id = ?)", CUSTOMER);
        jdbc.update("DELETE FROM sales_delivery WHERE customer_id = ?", CUSTOMER);
        jdbc.update("DELETE FROM sales_order_item WHERE order_id IN "
                + "(SELECT id FROM sales_order WHERE customer_id = ?)", CUSTOMER);
        jdbc.update("DELETE FROM sales_order WHERE customer_id = ?", CUSTOMER);
        jdbc.update("DELETE FROM purchase_receive_item WHERE receive_id IN "
                + "(SELECT id FROM purchase_receive WHERE supplier_id = ?)", SUPPLIER);
        jdbc.update("DELETE FROM purchase_receive WHERE supplier_id = ?", SUPPLIER);
        jdbc.update("DELETE FROM purchase_order_item WHERE order_id IN "
                + "(SELECT id FROM purchase_order WHERE supplier_id = ?)", SUPPLIER);
        jdbc.update("DELETE FROM purchase_order WHERE supplier_id = ?", SUPPLIER);
        jdbc.update("DELETE FROM inv_transaction WHERE material_id IN (?, ?)", MATERIAL, MATERIAL_PUR);
        jdbc.update("DELETE FROM inv_stock WHERE material_id IN (?, ?)", MATERIAL, MATERIAL_PUR);
        seed();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("M38 客户账期 60 天 → 应收到期日 = 出库日 + 60")
    void customerCreditDaysDrivesDueDate() {
        setCustomerCreditDays(60);
        LocalDate deliveryDate = LocalDate.of(2026, 3, 10);
        FinReceivable ar = receivableOf(approvedDelivery(null, deliveryDate, "10"));
        assertNotNull(ar, "出库审核应生成应收");
        assertEquals(deliveryDate.plusDays(60), ar.getDueDate(), "到期日必须按客户账期 60 天算");
    }

    @Test
    @DisplayName("M38 客户账期 0（现结）→ 到期日 = 出库日，不是被当成未设置退回 30")
    void zeroCreditDaysMeansCashOnDelivery() {
        setCustomerCreditDays(0);
        LocalDate deliveryDate = LocalDate.of(2026, 3, 11);
        FinReceivable ar = receivableOf(approvedDelivery(null, deliveryDate, "10"));
        assertNotNull(ar);
        assertEquals(deliveryDate, ar.getDueDate(), "0 天账期 = 现结，到期日就是出库日");
    }

    @Test
    @DisplayName("M38 订单账期 45 覆盖客户账期 60")
    void orderPaymentDaysOverridesCustomer() {
        setCustomerCreditDays(60);
        LocalDate deliveryDate = LocalDate.of(2026, 3, 12);
        FinReceivable ar = receivableOf(approvedDelivery(45, deliveryDate, "10"));
        assertNotNull(ar);
        assertEquals(deliveryDate.plusDays(45), ar.getDueDate(), "订单级账期优先于客户账期");
    }

    @Test
    @DisplayName("M38 订单账期留空（null）→ 跟随客户账期，不是钉死 30")
    void nullOrderPaymentDaysFallsBackToCustomer() {
        setCustomerCreditDays(60);
        LocalDate d1 = LocalDate.of(2026, 3, 13);
        FinReceivable first = receivableOf(approvedDelivery(null, d1, "5"));
        assertEquals(d1.plusDays(60), first.getDueDate());

        // 客户账期改成 90 后，新单要跟着变（证明「未覆盖」是活的，不是 30）
        setCustomerCreditDays(90);
        LocalDate d2 = LocalDate.of(2026, 3, 14);
        FinReceivable second = receivableOf(approvedDelivery(null, d2, "5"));
        assertEquals(d2.plusDays(90), second.getDueDate(), "客户账期改了，未覆盖的新单要跟着变");
    }

    @Test
    @DisplayName("M38 客户已软删 → 退到 30 天，不抛异常")
    void missingCustomerFallsBackToThirty() {
        // 订单必须先建（客户还在），再软删客户，再出库——模拟历史数据里客户已归档
        SalesOrder order = approvedOrder(null, "10");
        BaseCustomer customer = customerMapper.selectById(CUSTOMER);
        customerMapper.deleteById(customer.getId());

        LocalDate deliveryDate = LocalDate.of(2026, 3, 15);
        SalesDelivery delivery = newDelivery(order, deliveryDate, "10");   // 内部已审核（无审批规则时直接落地）
        FinReceivable ar = receivableOf(delivery);
        assertNotNull(ar, "客户查不到也不能挡住出库");
        assertEquals(deliveryDate.plusDays(30), ar.getDueDate(), "客户查不到时退到 30 天");
    }

    @Test
    @DisplayName("M38 供应商账期 90 天 → 应付到期日 = 入库日 + 90")
    void supplierCreditDaysDrivesDueDate() {
        setSupplierCreditDays(90);
        LocalDate receiveDate = LocalDate.of(2026, 3, 16);
        FinPayable ap = payableOf(approvedReceive(null, receiveDate, "10"));
        assertNotNull(ap, "入库审核应生成应付");
        assertEquals(receiveDate.plusDays(90), ap.getDueDate(), "到期日必须按供应商账期 90 天算");
    }

    @Test
    @DisplayName("M38 采购订单账期 15 覆盖供应商账期 90")
    void purchaseOrderPaymentDaysOverridesSupplier() {
        setSupplierCreditDays(90);
        LocalDate receiveDate = LocalDate.of(2026, 3, 17);
        FinPayable ap = payableOf(approvedReceive(15, receiveDate, "10"));
        assertNotNull(ap);
        assertEquals(receiveDate.plusDays(15), ap.getDueDate(), "采购订单级账期优先于供应商账期");
    }

    @Test
    @DisplayName("M38 账期越界（400 天）→ 10001，不允许写进订单")
    void outOfRangePaymentDaysRejected() {
        BusinessException ex = assertThrows(BusinessException.class, () -> approvedOrder(400, "10"));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode(), "账期越界要报参数错误");

        SalesOrderRequest req = new SalesOrderRequest();
        req.setCustomerId(CUSTOMER);
        req.setOrderDate(LocalDate.now());
        req.setPaymentDays(-1);
        SalesOrderRequest.Item item = new SalesOrderRequest.Item();
        item.setMaterialId(MATERIAL);
        item.setQuantity(new BigDecimal("1"));
        item.setPrice(new BigDecimal("10"));
        req.setItems(List.of(item));
        BusinessException negative = assertThrows(BusinessException.class, () -> salesOrderService.create(req));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), negative.getCode(), "负数账期也要拒");
    }

    /**
     * 验收锚点：账期改动必须一路传导到账龄表的逾期列。
     * <p>60 天账期 + 出库日 2026-04-01，查 2026-07-15：
     * 账龄 105 天（落 90 天以上档）、逾期 45 天；
     * 若还是老的硬编码 30 天，逾期会是 75 天——断言精确到天，错一位就红。
     */
    @Test
    @DisplayName("M38 60 天账期传导到账龄：逾期 45 天（不是 75 天），账龄 105 天落 90+ 档")
    void paymentTermReachesAgingBucket() {
        setCustomerCreditDays(60);
        LocalDate deliveryDate = LocalDate.of(2026, 4, 1);
        approvedDelivery(null, deliveryDate, "10");   // 金额 = 10 × 10 = 100

        LocalDate asOf = LocalDate.of(2026, 7, 15);
        AgingSummary aging = agingService.summary("RECEIVABLE", asOf, "BIZ_DATE", null, null, null, null);

        AgingPartnerRow row = aging.getRows().stream()
                .filter(r -> CUSTOMER.equals(r.getPartnerId()))
                .findFirst().orElse(null);
        assertNotNull(row, "该客户应在账龄表里");
        assertDecimal("100", row.getOutstanding());
        assertDecimal("100", row.getOverdueAmount(), "已过期，全部计入逾期");
        assertEquals(45, row.getMaxOverdueDays(), "账期 60 天 → 逾期 45 天；若仍硬编码 30 天会是 75");
        assertDecimal("100", row.getBucketOver90(), "账龄 105 天落 90 天以上档");
        assertDecimal("0", row.getBucket0To30());
    }

    // ---------------- 夹具 ----------------

    private void seed() {
        upsertCustomer();
        upsertSupplier();
        upsertMaterial(MATERIAL, "PT-SALE-MAT", "账期测试销售物料");
        upsertMaterial(MATERIAL_PUR, "PT-PUR-MAT", "账期测试采购物料");
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse warehouse = new BaseWarehouse();
            warehouse.setId(WAREHOUSE);
            warehouse.setCode("PT-WH");
            warehouse.setName("账期测试仓");
            warehouse.setStatus("ENABLED");
            warehouse.setDeleted(false);
            warehouseMapper.insert(warehouse);
        }
        // 出库要扣库存，先备料（采购入库是增库存，不需要备）
        if (inventoryService.getStock(MATERIAL, WAREHOUSE) == null) {
            inventoryService.increase(MATERIAL, WAREHOUSE, new BigDecimal("100"), new BigDecimal("5"),
                    "PUR_IN", "PAYMENT-TERM", 1L, "PAYMENT-TERM-INIT");
        }
    }

    private void upsertCustomer() {
        BaseCustomer existing = customerMapper.selectById(CUSTOMER);
        if (existing == null) {
            BaseCustomer customer = new BaseCustomer();
            customer.setId(CUSTOMER);
            customer.setCode("PT-CUS");
            customer.setName("账期测试客户");
            customer.setStatus("ENABLED");
            customer.setDeleted(false);
            customer.setCreditDays(30);
            customerMapper.insert(customer);
        }
    }

    private void upsertSupplier() {
        BaseSupplier existing = supplierMapper.selectById(SUPPLIER);
        if (existing == null) {
            BaseSupplier supplier = new BaseSupplier();
            supplier.setId(SUPPLIER);
            supplier.setCode("PT-SUP");
            supplier.setName("账期测试供应商");
            supplier.setStatus("ENABLED");
            supplier.setDeleted(false);
            supplier.setCreditDays(30);
            supplierMapper.insert(supplier);
        }
    }

    private void upsertMaterial(Long id, String code, String name) {
        if (materialMapper.selectById(id) != null) return;
        BaseMaterial material = new BaseMaterial();
        material.setId(id);
        material.setCode(code);
        material.setName(name);
        material.setUnit("PCS");
        material.setStatus("ENABLED");
        material.setDeleted(false);
        materialMapper.insert(material);
    }

    /** 直接改客户账期（走 mapper，绕开保存校验——校验由 outOfRangePaymentDaysRejected 覆盖） */
    private void setCustomerCreditDays(int days) {
        BaseCustomer customer = customerMapper.selectById(CUSTOMER);
        customer.setCreditDays(days);
        customerMapper.updateById(customer);
    }

    private void setSupplierCreditDays(int days) {
        BaseSupplier supplier = supplierMapper.selectById(SUPPLIER);
        supplier.setCreditDays(days);
        supplierMapper.updateById(supplier);
    }

    private SalesOrder approvedOrder(Integer paymentDays, String qty) {
        SalesOrderRequest req = new SalesOrderRequest();
        req.setCustomerId(CUSTOMER);
        req.setOrderDate(LocalDate.now());
        req.setPaymentDays(paymentDays);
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

    private SalesDelivery approvedDelivery(Integer paymentDays, LocalDate deliveryDate, String qty) {
        return deliveryService.detail(newDelivery(approvedOrder(paymentDays, qty), deliveryDate, qty).getId())
                .getDelivery();
    }

    private SalesDelivery newDelivery(SalesOrder order, LocalDate deliveryDate, String qty) {
        DeliveryRequest req = new DeliveryRequest();
        req.setOrderId(order.getId());
        req.setWarehouseId(WAREHOUSE);
        req.setDeliveryDate(deliveryDate);
        DeliveryRequest.Item item = new DeliveryRequest.Item();
        item.setOrderItemId(firstSalesOrderItem(order.getId()).getId());
        item.setQuantity(new BigDecimal(qty));
        req.setItems(List.of(item));
        SalesDelivery delivery = deliveryService.create(req);
        deliveryService.approve(delivery.getId());
        return delivery;
    }

    private SalesOrderItem firstSalesOrderItem(Long orderId) {
        return salesOrderItemMapper.selectList(new LambdaQueryWrapper<SalesOrderItem>()
                .eq(SalesOrderItem::getOrderId, orderId)).get(0);
    }

    private PurchaseReceive approvedReceive(Integer paymentDays, LocalDate receiveDate, String qty) {
        PurchaseOrderRequest orderReq = new PurchaseOrderRequest();
        orderReq.setSupplierId(SUPPLIER);
        orderReq.setOrderDate(LocalDate.now());
        orderReq.setPaymentDays(paymentDays);
        PurchaseOrderRequest.Item item = new PurchaseOrderRequest.Item();
        item.setMaterialId(MATERIAL_PUR);
        item.setQuantity(new BigDecimal(qty));
        item.setPrice(new BigDecimal("10"));
        orderReq.setItems(List.of(item));
        PurchaseOrder order = purchaseOrderService.create(orderReq);
        purchaseOrderService.submit(order.getId());
        purchaseOrderService.approve(order.getId());

        PurchaseOrderItem orderItem = purchaseOrderItemMapper.selectList(
                new LambdaQueryWrapper<PurchaseOrderItem>()
                        .eq(PurchaseOrderItem::getOrderId, order.getId())
                        .orderByAsc(PurchaseOrderItem::getId)).get(0);

        ReceiveRequest receiveReq = new ReceiveRequest();
        receiveReq.setOrderId(order.getId());
        receiveReq.setWarehouseId(WAREHOUSE);
        receiveReq.setReceiveDate(receiveDate);
        ReceiveRequest.Item line = new ReceiveRequest.Item();
        line.setOrderItemId(orderItem.getId());
        line.setQuantity(new BigDecimal(qty));
        receiveReq.setItems(List.of(line));
        PurchaseReceive receive = receiveService.create(receiveReq);
        receiveService.approve(receive.getId());
        return receive;
    }

    private FinReceivable receivableOf(SalesDelivery delivery) {
        return receivableMapper.selectOne(new LambdaQueryWrapper<FinReceivable>()
                .eq(FinReceivable::getBizType, "SALES_DELIVERY")
                .eq(FinReceivable::getBizId, delivery.getId()));
    }

    private FinPayable payableOf(PurchaseReceive receive) {
        return payableMapper.selectOne(new LambdaQueryWrapper<FinPayable>()
                .eq(FinPayable::getBizType, "PURCHASE_RECEIVE")
                .eq(FinPayable::getBizId, receive.getId()));
    }

    private void assertDecimal(String expected, BigDecimal actual) {
        assertDecimal(expected, actual, "");
    }

    private void assertDecimal(String expected, BigDecimal actual, String message) {
        assertNotNull(actual, message + "（值为 null）");
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                message + " 期望 " + expected + "，实际 " + actual.toPlainString());
    }
}
