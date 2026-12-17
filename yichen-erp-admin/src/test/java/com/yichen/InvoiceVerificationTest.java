package com.yichen;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.finance.dto.InvoiceCreateRequest;
import com.yichen.finance.dto.InvoiceIssueRequest;
import com.yichen.finance.dto.InvoiceItemRequest;
import com.yichen.finance.entity.FinInvoice;
import com.yichen.finance.entity.FinInvoiceItem;
import com.yichen.finance.entity.FinPayable;
import com.yichen.finance.mapper.FinPayableMapper;
import com.yichen.finance.service.InvoiceService;
import com.yichen.framework.config.TenantContext;
import com.yichen.common.spi.ReceiveLine;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M12-K-B：发票校验（行级三单匹配）。
 *
 * 链路：采购订单行 → 入库行 → 发票行。开票累加 `purchase_receive_item.invoiced_qty`，
 * 作废回退；订单行「已开票数量」由入库行汇总（展示字段，不落列）。
 */
class InvoiceVerificationTest extends PostgresIntegrationTest {

    private static final Long SUPPLIER = 890101L;
    private static final Long MATERIAL = 890102L;
    private static final Long WAREHOUSE = 890103L;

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
        jdbc.update("DELETE FROM fin_invoice_item");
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
    @DisplayName("按入库行开票：行级累加已开票数量，订单行汇总同步；作废回退")
    void invoiceByReceiveLineAccumulatesAndReverses() {
        Fixture f = fixture("100", "3.2");   // 入库 100 @3.2 = 应付 320

        FinInvoice first = invoiceService.create(rowInvoiceReq(f.payableId, f.receiveItemId, "30", null));
        assertEquals(1, first.getItems().size(), "按行开票应生成明细行");
        assertDecimal("96", first.getAmount(), "行金额 = 30 × 3.2");
        assertDecimal("0", invoicedQty(f.receiveItemId), "草稿不占已开票数量");

        invoiceService.issue(first.getId(), issueReq("IV-890101-1"));
        assertDecimal("30", invoicedQty(f.receiveItemId), "开票后入库行已开票数量 = 30");
        assertDecimal("96", payableInvoiced(f.payableId), "应付已开票金额 = 96");
        assertDecimal("30", orderItemInvoiced(first.getItems().get(0).getOrderItemId()), "订单行汇总 = 30");

        // 详情返回明细行
        FinInvoice detail = invoiceService.detail(first.getId());
        assertEquals(1, detail.getItems().size());
        assertDecimal("30", detail.getItems().get(0).getQuantity(), "明细行数量");

        invoiceService.voidInvoice(first.getId());
        assertDecimal("0", invoicedQty(f.receiveItemId), "作废后入库行已开票数量归零");
        assertDecimal("0", payableInvoiced(f.payableId), "作废后应付额度恢复");
        assertDecimal("0", orderItemInvoiced(first.getItems().get(0).getOrderItemId()), "订单行汇总归零");
    }

    @Test
    @DisplayName("行级超开被拒：数量超过入库行剩余可开票数量，且不落库")
    void rejectOverInvoiceOnLine() {
        Fixture f = fixture("100", "3.2");

        FinInvoice ok = invoiceService.create(rowInvoiceReq(f.payableId, f.receiveItemId, "70", null));
        invoiceService.issue(ok.getId(), issueReq("IV-890102-1"));
        assertDecimal("70", invoicedQty(f.receiveItemId), "第一张开 70");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> invoiceService.create(rowInvoiceReq(f.payableId, f.receiveItemId, "40", null)));
        assertTrue(ex.getMessage().contains("剩余可开票数量"), "超开要按剩余可开票数量报错：" + ex.getMessage());
        assertDecimal("70", invoicedQty(f.receiveItemId), "被拒后已开票数量不变");

        // 剩余 30 正好可以开完
        FinInvoice last = invoiceService.create(rowInvoiceReq(f.payableId, f.receiveItemId, "30", null));
        invoiceService.issue(last.getId(), issueReq("IV-890102-2"));
        assertDecimal("100", invoicedQty(f.receiveItemId), "开满 100");

        assertTrue(invoiceService.openReceiveLines(f.payableId).isEmpty(), "全部开完后没有可开票行");
    }

    @Test
    @DisplayName("并发保护：开票时入库行已被别处占用，条件更新 0 行 → 30002 且应付额度回滚")
    void failWhenLineAlreadyTakenAtIssueTime() {
        Fixture f = fixture("100", "3.2");

        FinInvoice invoice = invoiceService.create(rowInvoiceReq(f.payableId, f.receiveItemId, "5", null));
        // 模拟另一张发票抢先占用了 98 件（创建时校验已过，开票时才发现）
        jdbc.update("UPDATE purchase_receive_item SET invoiced_qty = 98 WHERE id = ?", f.receiveItemId);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> invoiceService.issue(invoice.getId(), issueReq("IV-890103-1")));
        assertEquals(30002, ex.getCode(), "状态类错误码");
        assertTrue(ex.getMessage().contains("超出本次入库数量"), ex.getMessage());
        assertDecimal("98", invoicedQty(f.receiveItemId), "失败的整单回滚，不动别人的占用");
        assertDecimal("0", payableInvoiced(f.payableId), "应付额度随事务回滚");
    }

    @Test
    @DisplayName("总额开票老流程仍可用；带明细行时总额与明细不一致要报错")
    void legacyFlowAndTotalMismatch() {
        Fixture f = fixture("100", "3.2");

        InvoiceCreateRequest legacy = new InvoiceCreateRequest();
        legacy.setInvoiceType("INPUT");
        legacy.setTargetId(f.payableId);
        legacy.setAmount(new BigDecimal("100"));
        FinInvoice invoice = invoiceService.create(legacy);
        invoiceService.issue(invoice.getId(), issueReq("IV-890104-1"));
        assertDecimal("100", payableInvoiced(f.payableId), "不带明细行仍按总额开票");
        assertDecimal("0", invoicedQty(f.receiveItemId), "老流程不写行级已开票数量");

        InvoiceCreateRequest mismatch = rowInvoiceReq(f.payableId, f.receiveItemId, "10", null);
        mismatch.setAmount(new BigDecimal("500"));
        BusinessException ex = assertThrows(BusinessException.class, () -> invoiceService.create(mismatch));
        assertTrue(ex.getMessage().contains("明细行合计"), ex.getMessage());
    }

    // ---------------- helpers ----------------

    private record Fixture(Long orderId, Long orderItemId, Long receiveId, Long receiveItemId, Long payableId) {}

    private Fixture fixture(String receiveQty, String price) {
        PurchaseOrderRequest orderReq = new PurchaseOrderRequest();
        orderReq.setSupplierId(SUPPLIER);
        orderReq.setOrderDate(LocalDate.now());
        PurchaseOrderRequest.Item item = new PurchaseOrderRequest.Item();
        item.setMaterialId(MATERIAL);
        item.setQuantity(new BigDecimal(receiveQty));
        item.setPrice(new BigDecimal(price));
        orderReq.setItems(List.of(item));
        PurchaseOrder order = orderService.create(orderReq);
        orderService.submit(order.getId());
        orderService.approve(order.getId());

        PurchaseOrderItem orderItem = orderItemMapper.selectList(new LambdaQueryWrapper<PurchaseOrderItem>()
                .eq(PurchaseOrderItem::getOrderId, order.getId()).orderByAsc(PurchaseOrderItem::getId)).get(0);

        ReceiveRequest receiveReq = new ReceiveRequest();
        receiveReq.setOrderId(order.getId());
        receiveReq.setWarehouseId(WAREHOUSE);
        receiveReq.setReceiveDate(LocalDate.now());
        ReceiveRequest.Item line = new ReceiveRequest.Item();
        line.setOrderItemId(orderItem.getId());
        line.setQuantity(new BigDecimal(receiveQty));
        receiveReq.setItems(List.of(line));
        PurchaseReceive receive = receiveService.create(receiveReq);
        receiveService.approve(receive.getId());

        Long receiveItemId = jdbc.queryForObject(
                "SELECT id FROM purchase_receive_item WHERE receive_id = ? ORDER BY id LIMIT 1",
                Long.class, receive.getId());
        FinPayable payable = payableMapper.selectOne(new LambdaQueryWrapper<FinPayable>()
                .eq(FinPayable::getBizType, "PURCHASE_RECEIVE")
                .eq(FinPayable::getBizId, receive.getId()));
        assertNotNull(payable, "入库审核应生成应付");
        return new Fixture(order.getId(), orderItem.getId(), receive.getId(), receiveItemId, payable.getId());
    }

    private InvoiceCreateRequest rowInvoiceReq(Long payableId, Long receiveItemId, String qty, String price) {
        InvoiceCreateRequest req = new InvoiceCreateRequest();
        req.setInvoiceType("INPUT");
        req.setTargetId(payableId);
        InvoiceItemRequest item = new InvoiceItemRequest();
        item.setReceiveItemId(receiveItemId);
        item.setQuantity(new BigDecimal(qty));
        if (price != null) {
            item.setPrice(new BigDecimal(price));
        }
        req.setItems(List.of(item));
        return req;
    }

    private InvoiceIssueRequest issueReq(String invoiceNo) {
        InvoiceIssueRequest req = new InvoiceIssueRequest();
        req.setInvoiceNo(invoiceNo);
        req.setInvoiceDate(LocalDate.now());
        return req;
    }

    private BigDecimal invoicedQty(Long receiveItemId) {
        return jdbc.queryForObject("SELECT COALESCE(invoiced_qty, 0) FROM purchase_receive_item WHERE id = ?",
                BigDecimal.class, receiveItemId);
    }

    private BigDecimal payableInvoiced(Long payableId) {
        return jdbc.queryForObject("SELECT COALESCE(invoiced_amount, 0) FROM fin_payable WHERE id = ?",
                BigDecimal.class, payableId);
    }

    private BigDecimal orderItemInvoiced(Long orderItemId) {
        PurchaseOrderItem item = orderService.detail(jdbc.queryForObject(
                "SELECT order_id FROM purchase_order_item WHERE id = ?", Long.class, orderItemId)).getItems().stream()
                .filter(it -> it.getId().equals(orderItemId)).findFirst().orElseThrow();
        return item.getInvoicedQty() == null ? BigDecimal.ZERO : item.getInvoicedQty();
    }

    private void assertDecimal(String expected, BigDecimal actual) {
        assertDecimal(expected, actual, "");
    }

    private void assertDecimal(String expected, BigDecimal actual, String message) {
        assertNotNull(actual, message + "（值为 null）");
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                message + " 期望 " + expected + "，实际 " + actual.toPlainString());
    }

    private void seedBaseData() {
        if (supplierMapper.selectById(SUPPLIER) == null) {
            BaseSupplier supplier = new BaseSupplier();
            supplier.setId(SUPPLIER);
            supplier.setCode("K-B-TEST-SUP");
            supplier.setName("发票校验测试供应商");
            supplier.setStatus("ENABLED");
            supplier.setDeleted(false);
            supplierMapper.insert(supplier);
        }
        if (materialMapper.selectById(MATERIAL) == null) {
            BaseMaterial material = new BaseMaterial();
            material.setId(MATERIAL);
            material.setCode("K-B-TEST-MAT");
            material.setName("发票校验测试物料");
            material.setUnit("PCS");
            material.setStatus("ENABLED");
            material.setDeleted(false);
            materialMapper.insert(material);
        }
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse warehouse = new BaseWarehouse();
            warehouse.setId(WAREHOUSE);
            warehouse.setCode("K-B-TEST-WH");
            warehouse.setName("发票校验测试仓");
            warehouse.setStatus("ENABLED");
            warehouse.setDeleted(false);
            warehouseMapper.insert(warehouse);
        }
    }
}
