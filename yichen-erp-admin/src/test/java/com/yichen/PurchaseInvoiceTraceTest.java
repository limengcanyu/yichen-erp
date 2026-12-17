package com.yichen;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.finance.dto.InvoiceCreateRequest;
import com.yichen.finance.dto.InvoiceIssueRequest;
import com.yichen.finance.entity.FinInvoice;
import com.yichen.finance.entity.FinPayable;
import com.yichen.finance.mapper.FinPayableMapper;
import com.yichen.finance.service.InvoiceService;
import com.yichen.framework.config.TenantContext;
import com.yichen.purchase.dto.PurchaseOrderRequest;
import com.yichen.purchase.dto.ReceiveRequest;
import com.yichen.purchase.entity.PurchaseOrder;
import com.yichen.purchase.entity.PurchaseOrderItem;
import com.yichen.purchase.entity.PurchaseReceive;
import com.yichen.purchase.mapper.PurchaseOrderItemMapper;
import com.yichen.purchase.mapper.PurchaseOrderMapper;
import com.yichen.purchase.service.PurchaseOrderService;
import com.yichen.purchase.service.PurchaseReceiveService;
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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M12-K-A：采购到开票追溯。
 *
 * 链路：PO → 入库审核（生成应付）→ 进项发票开票 → 发票可反查采购订单 + 采购订单看开票进度。
 * 只走真实 Service，验证的是「口径对不对」，接口层另有真机与浏览器回归。
 */
class PurchaseInvoiceTraceTest extends PostgresIntegrationTest {

    private static final Long SUPPLIER = 890001L;
    private static final Long MATERIAL = 890002L;
    private static final Long WAREHOUSE = 890003L;

    @Autowired private PurchaseOrderService orderService;
    @Autowired private PurchaseReceiveService receiveService;
    @Autowired private InvoiceService invoiceService;

    @Autowired private PurchaseOrderMapper orderMapper;
    @Autowired private PurchaseOrderItemMapper orderItemMapper;
    @Autowired private FinPayableMapper payableMapper;
    @Autowired private BaseSupplierMapper supplierMapper;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("DELETE FROM fin_invoice");
        jdbc.update("DELETE FROM fin_payable");
        jdbc.update("DELETE FROM fin_voucher_line");
        jdbc.update("DELETE FROM fin_voucher");
        jdbc.update("DELETE FROM purchase_receive_item WHERE receive_id IN "
                + "(SELECT id FROM purchase_receive WHERE supplier_id = ?)", SUPPLIER);
        jdbc.update("DELETE FROM purchase_receive WHERE supplier_id = ?", SUPPLIER);
        jdbc.update("DELETE FROM purchase_order_item WHERE order_id IN "
                + "(SELECT id FROM purchase_order WHERE supplier_id = ?)", SUPPLIER);
        jdbc.update("DELETE FROM purchase_order WHERE supplier_id = ?", SUPPLIER);
        jdbc.update("DELETE FROM inv_transaction WHERE material_id = ?", MATERIAL);
        jdbc.update("DELETE FROM inv_stock WHERE material_id = ?", MATERIAL);
        jdbc.update("DELETE FROM inv_stock_daily WHERE material_id = ?", MATERIAL);
        seedBaseData();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("采购订单开票进度：未开票 → 部分开票 → 已开票，作废后回退；分母是已入库金额")
    void orderInvoiceProgressFollowsInvoicing() {
        PurchaseOrder order = approvedOrder("10", "10");
        PurchaseReceive receive = receive(order.getId(), "10");
        receiveService.approve(receive.getId());

        PurchaseOrder listed = findInPage(order.getId());
        assertDecimal("100", listed.getReceivedAmount());
        assertDecimal("0", listed.getInvoicedAmount());
        assertEquals(PurchaseOrderService.INVOICE_NOT, listed.getInvoiceStatus());

        Long payableId = payableId(receive.getId());
        FinInvoice first = createInvoice(payableId, "40");
        invoiceService.issue(first.getId(), issueReq("NO-890-1"));

        listed = findInPage(order.getId());
        assertDecimal("40", listed.getInvoicedAmount());
        assertEquals(PurchaseOrderService.INVOICE_PARTIAL, listed.getInvoiceStatus());

        FinInvoice second = createInvoice(payableId, "60");
        invoiceService.issue(second.getId(), issueReq("NO-890-2"));

        listed = findInPage(order.getId());
        assertDecimal("100", listed.getInvoicedAmount());
        assertEquals(PurchaseOrderService.INVOICE_DONE, listed.getInvoiceStatus());

        invoiceService.voidInvoice(second.getId());
        listed = findInPage(order.getId());
        assertDecimal("40", listed.getInvoicedAmount());
        assertEquals(PurchaseOrderService.INVOICE_PARTIAL, listed.getInvoiceStatus());

        // 详情与列表口径一致
        PurchaseOrder detail = orderService.detail(order.getId()).getOrder();
        assertDecimal("40", detail.getInvoicedAmount());
        assertEquals(PurchaseOrderService.INVOICE_PARTIAL, detail.getInvoiceStatus());
    }

    @Test
    @DisplayName("发票列表回填来源采购订单号，可按订单号筛选；查不到与销项类型都返回空页")
    void invoiceListTraceToPurchaseOrder() {
        PurchaseOrder order = approvedOrder("10", "10");
        PurchaseReceive receive = receive(order.getId(), "10");
        receiveService.approve(receive.getId());

        Long payableId = payableId(receive.getId());
        FinInvoice invoice = createInvoice(payableId, "100");
        invoiceService.issue(invoice.getId(), issueReq("NO-890-3"));

        List<FinInvoice> input = invoiceService.page(1, 20, "INPUT", null, null, null, null).getRecords();
        FinInvoice hit = input.stream().filter(i -> i.getId().equals(invoice.getId())).findFirst().orElse(null);
        assertNotNull(hit, "新开的进项发票应在列表里");
        assertEquals(order.getDocNo(), hit.getPurchaseOrderNo(), "进项发票要回填来源采购订单号");

        List<Long> byOrder = invoiceService.page(1, 20, "INPUT", null, null, null, order.getDocNo())
                .getRecords().stream().map(FinInvoice::getId).toList();
        assertTrue(byOrder.contains(invoice.getId()), "按采购订单号应筛到该发票");

        assertTrue(invoiceService.page(1, 20, "INPUT", null, null, null, "PO-不存在").getRecords().isEmpty(),
                "订单号查不到时返回空页，不能退化成不筛");
        assertTrue(invoiceService.page(1, 20, "OUTPUT", null, null, null, order.getDocNo()).getRecords().isEmpty(),
                "销项发票没有采购订单，按订单号筛必然为空");

        // 未开票的草稿发票不应影响订单开票金额（额度只在开票时累加）
        PurchaseOrder listed = findInPage(order.getId());
        assertDecimal("100", listed.getInvoicedAmount());
        assertEquals(PurchaseOrderService.INVOICE_DONE, listed.getInvoiceStatus());
    }

    @Test
    @DisplayName("按开票状态筛选是两跳：命中为空返回空页，不回退成全量")
    void filterByInvoiceStatus() {
        PurchaseOrder order = approvedOrder("10", "10");
        PurchaseReceive receive = receive(order.getId(), "10");
        receiveService.approve(receive.getId());
        Long payableId = payableId(receive.getId());
        FinInvoice invoice = createInvoice(payableId, "100");
        invoiceService.issue(invoice.getId(), issueReq("NO-890-4"));

        List<Long> partial = orderService.page(1, 20, order.getDocNo(), null, null, 7, null,
                        PurchaseOrderService.INVOICE_PARTIAL)
                .getRecords().stream().map(PurchaseOrder::getId).toList();
        assertTrue(partial.isEmpty(), "已全额开票的单不该出现在「部分开票」里");

        List<Long> done = orderService.page(1, 20, order.getDocNo(), null, null, 7, null,
                        PurchaseOrderService.INVOICE_DONE)
                .getRecords().stream().map(PurchaseOrder::getId).toList();
        assertTrue(done.contains(order.getId()), "全额开票的单应命中「已开票」");

        assertTrue(orderService.page(1, 20, "PO-不存在", null, null, 7, null,
                PurchaseOrderService.INVOICE_DONE).getRecords().isEmpty(), "无候选单时返回空页");
    }

    // ---------------- helpers ----------------

    private PurchaseOrder findInPage(Long orderId) {
        return orderService.page(1, 20, null, null, null, 7, null, null).getRecords().stream()
                .filter(o -> o.getId().equals(orderId)).findFirst()
                .orElseThrow(() -> new AssertionError("订单不在列表里"));
    }

    private PurchaseOrder newOrder(String qty, String price) {
        PurchaseOrderRequest req = new PurchaseOrderRequest();
        req.setSupplierId(SUPPLIER);
        req.setOrderDate(LocalDate.now());
        PurchaseOrderRequest.Item item = new PurchaseOrderRequest.Item();
        item.setMaterialId(MATERIAL);
        item.setQuantity(new BigDecimal(qty));
        item.setPrice(new BigDecimal(price));
        req.setItems(List.of(item));
        return orderService.create(req);
    }

    private PurchaseOrder approvedOrder(String qty, String price) {
        PurchaseOrder order = newOrder(qty, price);
        orderService.submit(order.getId());
        orderService.approve(order.getId());
        return orderMapper.selectById(order.getId());
    }

    private PurchaseReceive receive(Long orderId, String qty) {
        PurchaseOrderItem item = orderItemMapper.selectList(new LambdaQueryWrapper<PurchaseOrderItem>()
                .eq(PurchaseOrderItem::getOrderId, orderId).orderByAsc(PurchaseOrderItem::getId)).get(0);
        ReceiveRequest req = new ReceiveRequest();
        req.setOrderId(orderId);
        req.setWarehouseId(WAREHOUSE);
        req.setReceiveDate(LocalDate.now());
        ReceiveRequest.Item line = new ReceiveRequest.Item();
        line.setOrderItemId(item.getId());
        line.setQuantity(new BigDecimal(qty));
        req.setItems(List.of(line));
        return receiveService.create(req);
    }

    private Long payableId(Long receiveId) {
        FinPayable payable = payableMapper.selectOne(new LambdaQueryWrapper<FinPayable>()
                .eq(FinPayable::getBizType, "PURCHASE_RECEIVE")
                .eq(FinPayable::getBizId, receiveId));
        assertNotNull(payable, "入库审核应生成应付");
        return payable.getId();
    }

    private FinInvoice createInvoice(Long payableId, String amount) {
        InvoiceCreateRequest req = new InvoiceCreateRequest();
        req.setInvoiceType("INPUT");
        req.setTargetId(payableId);
        req.setAmount(new BigDecimal(amount));
        return invoiceService.create(req);
    }

    private InvoiceIssueRequest issueReq(String invoiceNo) {
        InvoiceIssueRequest req = new InvoiceIssueRequest();
        req.setInvoiceNo(invoiceNo);
        req.setInvoiceDate(LocalDate.now());
        return req;
    }

    private void seedBaseData() {
        if (supplierMapper.selectById(SUPPLIER) == null) {
            BaseSupplier supplier = new BaseSupplier();
            supplier.setId(SUPPLIER);
            supplier.setCode("K-A-TEST-SUP");
            supplier.setName("采购开票追溯测试供应商");
            supplier.setStatus("ENABLED");
            supplier.setDeleted(false);
            supplierMapper.insert(supplier);
        }
        if (materialMapper.selectById(MATERIAL) == null) {
            BaseMaterial material = new BaseMaterial();
            material.setId(MATERIAL);
            material.setCode("K-A-TEST-MAT");
            material.setName("采购开票追溯测试物料");
            material.setUnit("PCS");
            material.setStatus("ENABLED");
            material.setDeleted(false);
            materialMapper.insert(material);
        }
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse warehouse = new BaseWarehouse();
            warehouse.setId(WAREHOUSE);
            warehouse.setCode("K-A-TEST-WH");
            warehouse.setName("采购开票追溯测试仓");
            warehouse.setStatus("ENABLED");
            warehouse.setDeleted(false);
            warehouseMapper.insert(warehouse);
        }
    }

    private void assertDecimal(String expected, BigDecimal actual) {
        assertNotNull(actual, "金额不应为空");
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                "期望 " + expected + "，实际 " + actual.toPlainString());
    }
}
