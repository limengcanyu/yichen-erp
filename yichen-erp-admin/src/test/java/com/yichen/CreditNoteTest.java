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
import com.yichen.finance.dto.RedInvoiceCreateRequest;
import com.yichen.finance.dto.RedInvoiceItemRequest;
import com.yichen.finance.entity.FinInvoice;
import com.yichen.finance.entity.FinInvoiceItem;
import com.yichen.finance.entity.FinPayable;
import com.yichen.finance.mapper.FinInvoiceMapper;
import com.yichen.finance.mapper.FinPayableMapper;
import com.yichen.finance.service.InvoiceService;
import com.yichen.framework.config.TenantContext;
import com.yichen.purchase.dto.PurchaseOrderRequest;
import com.yichen.purchase.dto.ReceiveRequest;
import com.yichen.purchase.dto.ReturnCreateRequest;
import com.yichen.purchase.entity.PurchaseOrder;
import com.yichen.purchase.entity.PurchaseOrderItem;
import com.yichen.purchase.entity.PurchaseReceive;
import com.yichen.purchase.entity.PurchaseReturn;
import com.yichen.purchase.mapper.PurchaseOrderItemMapper;
import com.yichen.purchase.service.PurchaseOrderService;
import com.yichen.purchase.service.PurchaseReceiveService;
import com.yichen.purchase.service.PurchaseReturnService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M46：红字发票（销售/采购折让）。
 *
 * <p>两条业务规则：① 当月可作废、跨月只能红冲；② 红字金额存正数 + {@code direction=RED}，
 * 净额 = 正常票 − 红字。红冲只冲金额：不生成凭证、不改原发票状态、不动退货单。</p>
 */
class CreditNoteTest extends PostgresIntegrationTest {

    private static final Long SUPPLIER = 890401L;
    private static final Long MATERIAL = 890402L;
    private static final Long WAREHOUSE = 890403L;
    private static final Long CUSTOMER = 890404L;
    private static final Long FAKE_RECEIVABLE = 890405L;
    private static final Long MISSING_RETURN = 890499L;

    @Autowired private PurchaseOrderService orderService;
    @Autowired private PurchaseReceiveService receiveService;
    @Autowired private PurchaseReturnService returnService;
    @Autowired private InvoiceService invoiceService;

    @Autowired private PurchaseOrderItemMapper orderItemMapper;
    @Autowired private FinPayableMapper payableMapper;
    @Autowired private FinInvoiceMapper invoiceMapper;
    @Autowired private BaseSupplierMapper supplierMapper;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;

    private LocalDate lastMonth;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        lastMonth = LocalDate.now().minusMonths(1).withDayOfMonth(1);
        jdbc.update("DELETE FROM fin_invoice_item");
        jdbc.update("DELETE FROM fin_invoice");
        jdbc.update("DELETE FROM fin_payable");
        jdbc.update("DELETE FROM fin_receivable");
        jdbc.update("DELETE FROM fin_voucher_line");
        jdbc.update("DELETE FROM fin_voucher");
        jdbc.update("DELETE FROM purchase_return_item WHERE return_id IN "
                + "(SELECT id FROM purchase_return WHERE supplier_id = ?)", SUPPLIER);
        jdbc.update("DELETE FROM purchase_return WHERE supplier_id = ?", SUPPLIER);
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
    @DisplayName("跨月整单红冲：应付已开票额与入库行已开票数量全部回退，原发票仍为已开票")
    void fullRedReversesEverything() {
        Fixture f = fixture("100", "1");           // 入库 100 @1 = 应付 100
        FinInvoice normal = issueRowInvoice(f, "100", lastMonth, "JX-890401-1");
        assertDecimal("100", payableInvoiced(f.payableId), "正常票开完应付已开票 100");
        assertDecimal("100", invoicedQty(f.receiveItemId), "入库行已开票 100");

        RedInvoiceCreateRequest req = new RedInvoiceCreateRequest();
        req.setOriginalInvoiceId(normal.getId());
        FinInvoice red = invoiceService.createRed(req);
        assertEquals(FinInvoice.DIRECTION_RED, red.getDirection(), "红字方向");
        assertTrue(red.getDocNo().startsWith("HZ"), "红字单号前缀 HZ：" + red.getDocNo());
        assertEquals(normal.getId(), red.getOriginalInvoiceId(), "引用原发票");
        assertEquals(normal.getDocNo(), red.getOriginalDocNo(), "回填原发票号");
        assertDecimal("100", red.getAmount(), "整单红冲按原票金额");
        assertEquals(1, red.getItems().size(), "按原发票行复制红字行");
        FinInvoiceItem redItem = red.getItems().get(0);
        assertEquals(normal.getItems().get(0).getId(), redItem.getOriginalItemId(), "红字行指向原行");
        assertDecimal("100", payableInvoiced(f.payableId), "草稿红字不占额度");

        invoiceService.issue(red.getId(), issueReq("HZ-890401-1", LocalDate.now()));
        assertDecimal("0", payableInvoiced(f.payableId), "红字开票后应付已开票额归零");
        assertDecimal("0", invoicedQty(f.receiveItemId), "入库行已开票数量回退为 0");
        assertEquals("ISSUED", invoiceMapper.selectById(normal.getId()).getStatus(), "原发票状态不变");

        // 列表按 direction 过滤
        assertEquals(1, invoiceService.page(1, 20, "INPUT", null, null, null, null, "RED")
                .getRecords().size(), "红字筛选只返回红字票");
        assertEquals(1, invoiceService.page(1, 20, "INPUT", null, null, null, null, "NORMAL")
                .getRecords().size(), "正常票筛选");
        assertEquals(2, invoiceService.page(1, 20, "INPUT", null, null, null, null, null)
                .getRecords().size(), "不传 direction 返回全部");
    }

    @Test
    @DisplayName("部分红冲两次冲完；已全额红冲后不能再红冲")
    void partialRedUntilExhausted() {
        Fixture f = fixture("100", "1");
        FinInvoice normal = issueRowInvoice(f, "100", lastMonth, "JX-890402-1");

        FinInvoice red40 = invoiceService.createRed(redReq(normal.getId(), normal, "40"));
        assertDecimal("40", red40.getAmount(), "部分红冲金额按数量 × 原单价");
        invoiceService.issue(red40.getId(), issueReq("HZ-890402-1", LocalDate.now()));
        assertDecimal("60", payableInvoiced(f.payableId), "已开票额 100 − 40 = 60");
        assertDecimal("60", invoicedQty(f.receiveItemId), "入库行已开票 60");

        FinInvoice red60 = invoiceService.createRed(redReq(normal.getId(), normal, "60"));
        invoiceService.issue(red60.getId(), issueReq("HZ-890402-2", LocalDate.now()));
        assertDecimal("0", payableInvoiced(f.payableId), "全部冲完");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> invoiceService.createRed(redReq(normal.getId(), normal, "1")));
        assertTrue(ex.getMessage().contains("已全额红冲"), ex.getMessage());
    }

    @Test
    @DisplayName("红冲金额超过剩余可红冲额度被拒，且不落库")
    void redOverLimitRejected() {
        Fixture f = fixture("100", "1");
        FinInvoice normal = issueRowInvoice(f, "100", lastMonth, "JX-890403-1");

        RedInvoiceCreateRequest req = redReq(normal.getId(), normal, "100");
        req.getItems().get(0).setAmount(new BigDecimal("101"));
        BusinessException ex = assertThrows(BusinessException.class, () -> invoiceService.createRed(req));
        assertTrue(ex.getMessage().contains("可红冲额度"), ex.getMessage());
        assertEquals(0, invoiceMapper.selectCount(new LambdaQueryWrapper<FinInvoice>()
                .eq(FinInvoice::getDirection, "RED")), "被拒后没有红字票落库");
    }

    @Test
    @DisplayName("原发票已作废时不能红冲，红字也不能再被红冲")
    void redRequiresIssuedOriginal() {
        Fixture f = fixture("100", "1");
        FinInvoice normal = issueRowInvoice(f, "100", LocalDate.now(), "JX-890404-1");
        invoiceService.voidInvoice(normal.getId());

        BusinessException ex = assertThrows(BusinessException.class, () -> invoiceService.createRed(
                redReq(normal.getId(), normal, "10")));
        assertTrue(ex.getMessage().contains("只有已开票的原发票可以红冲"), ex.getMessage());

        // 红字票自己不能再被红冲
        Fixture g = fixture("50", "1");
        FinInvoice normal2 = issueRowInvoice(g, "50", lastMonth, "JX-890404-2");
        FinInvoice red = invoiceService.createRed(redReq(normal2.getId(), normal2, "10"));
        BusinessException ex2 = assertThrows(BusinessException.class,
                () -> invoiceService.createRed(redReq(red.getId(), red, "5")));
        assertTrue(ex2.getMessage().contains("红字发票不能再被红冲"), ex2.getMessage());
    }

    @Test
    @DisplayName("原发票已开红字时不能作废，额度与原票状态都不变")
    void voidRejectedWhenRedIssued() {
        Fixture f = fixture("100", "1");
        FinInvoice normal = issueRowInvoice(f, "100", LocalDate.now(), "JX-890405-1");
        FinInvoice red = invoiceService.createRed(redReq(normal.getId(), normal, "30"));
        invoiceService.issue(red.getId(), issueReq("HZ-890405-1", LocalDate.now()));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> invoiceService.voidInvoice(normal.getId()));
        assertTrue(ex.getMessage().contains("已开具红字发票"), ex.getMessage());
        assertEquals("ISSUED", invoiceMapper.selectById(normal.getId()).getStatus(), "原票仍已开票");
        assertDecimal("70", payableInvoiced(f.payableId), "作废被拒，额度保持 70");
        assertDecimal("70", invoicedQty(f.receiveItemId), "入库行已开票保持 70");
    }

    @Test
    @DisplayName("当月发票可以作废，额度与行级数量都回退")
    void voidCurrentMonthAllowed() {
        Fixture f = fixture("100", "1");
        FinInvoice normal = issueRowInvoice(f, "100", LocalDate.now(), "JX-890406-1");

        invoiceService.voidInvoice(normal.getId());
        assertEquals("VOID", invoiceMapper.selectById(normal.getId()).getStatus(), "作废成功");
        assertDecimal("0", payableInvoiced(f.payableId), "应付额度恢复");
        assertDecimal("0", invoicedQty(f.receiveItemId), "入库行已开票归零");
    }

    @Test
    @DisplayName("跨月发票不能作废，提示改为开具红字发票")
    void voidCrossMonthRejected() {
        Fixture f = fixture("100", "1");
        FinInvoice normal = issueRowInvoice(f, "100", lastMonth, "JX-890407-1");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> invoiceService.voidInvoice(normal.getId()));
        assertEquals(30002, ex.getCode(), "状态类错误码");
        assertTrue(ex.getMessage().contains("跨月发票不能作废"), ex.getMessage());
        assertTrue(ex.getMessage().contains("红字发票"), "要引导到红冲：" + ex.getMessage());
        assertEquals("ISSUED", invoiceMapper.selectById(normal.getId()).getStatus(), "作废被拒");
        assertDecimal("100", payableInvoiced(f.payableId), "额度不变");
    }

    @Test
    @DisplayName("作废红字票把冲掉的额度加回来（方向分支不能写反）")
    void voidRedAddsBack() {
        Fixture f = fixture("100", "1");
        FinInvoice normal = issueRowInvoice(f, "100", lastMonth, "JX-890408-1");
        FinInvoice red = invoiceService.createRed(redReq(normal.getId(), normal, "40"));
        invoiceService.issue(red.getId(), issueReq("HZ-890408-1", LocalDate.now()));
        assertDecimal("60", payableInvoiced(f.payableId), "红冲后 60");
        assertDecimal("60", invoicedQty(f.receiveItemId), "入库行 60");

        invoiceService.voidInvoice(red.getId());
        assertEquals("VOID", invoiceMapper.selectById(red.getId()).getStatus(), "红字作废成功");
        assertDecimal("100", payableInvoiced(f.payableId), "作废红字要把 40 加回来");
        assertDecimal("100", invoicedQty(f.receiveItemId), "入库行已开票回到 100");
        assertDecimal("100", invoiceService.createRed(redReq(normal.getId(), normal, "100"))
                .getAmount(), "作废红字后额度恢复，可再次全额红冲");
    }

    @Test
    @DisplayName("部分红冲后入库行重新出现可开票数量")
    void partialRedReopensReceiveLines() {
        Fixture f = fixture("100", "1");
        FinInvoice normal = issueRowInvoice(f, "100", lastMonth, "JX-890409-1");
        assertTrue(invoiceService.openReceiveLines(f.payableId).isEmpty(), "全额开票后没有可开票行");

        FinInvoice red = invoiceService.createRed(redReq(normal.getId(), normal, "40"));
        invoiceService.issue(red.getId(), issueReq("HZ-890409-1", LocalDate.now()));

        List<com.yichen.common.spi.ReceiveLine> lines = invoiceService.openReceiveLines(f.payableId);
        assertEquals(1, lines.size(), "重新出现 1 条可开票行");
        assertDecimal("40", lines.get(0).openQty(), "可开票数量 = 红冲回来的 40");
    }

    @Test
    @DisplayName("同一退货单 + 同一原发票只能红冲一次")
    void duplicateRedForSameReturnRejected() {
        Fixture f = fixture("100", "1");
        FinInvoice normal = issueRowInvoice(f, "100", lastMonth, "JX-890410-1");

        RedInvoiceCreateRequest first = redReq(normal.getId(), normal, "20");
        first.setSourceBizType("PUR_RET");
        first.setSourceBizId(MISSING_RETURN);
        invoiceService.issue(invoiceService.createRed(first).getId(), issueReq("HZ-890410-1", LocalDate.now()));

        RedInvoiceCreateRequest again = redReq(normal.getId(), normal, "20");
        again.setSourceBizType("PUR_RET");
        again.setSourceBizId(MISSING_RETURN);
        BusinessException ex = assertThrows(BusinessException.class, () -> invoiceService.createRed(again));
        assertTrue(ex.getMessage().contains("不能重复红冲"), ex.getMessage());

        // 类型与发票类型不匹配要拒
        RedInvoiceCreateRequest wrongType = redReq(normal.getId(), normal, "10");
        wrongType.setSourceBizType("SAL_RET");
        wrongType.setSourceBizId(MISSING_RETURN);
        BusinessException ex2 = assertThrows(BusinessException.class,
                () -> invoiceService.createRed(wrongType));
        assertTrue(ex2.getMessage().contains("不匹配"), ex2.getMessage());
    }

    @Test
    @DisplayName("挂退货单时红冲金额不得超过退货单金额")
    void redOverReturnAmountRejected() {
        Fixture f = fixture("100", "1");
        FinInvoice normal = issueRowInvoice(f, "100", lastMonth, "JX-890411-1");
        PurchaseReturn ret = createReturn(f, "20");     // 退货单金额 20

        RedInvoiceCreateRequest req = redReq(normal.getId(), normal, "30");
        req.setSourceBizType("PUR_RET");
        req.setSourceBizId(ret.getId());
        BusinessException ex = assertThrows(BusinessException.class, () -> invoiceService.createRed(req));
        assertTrue(ex.getMessage().contains("超过退货单金额"), ex.getMessage());

        RedInvoiceCreateRequest ok = redReq(normal.getId(), normal, "20");
        ok.setSourceBizType("PUR_RET");
        ok.setSourceBizId(ret.getId());
        assertDecimal("20", invoiceService.createRed(ok).getAmount(), "等于退货单金额可以红冲");
    }

    @Test
    @DisplayName("端到端：全额开票把可冲减额度占满 → 退货被拒 → 红冲后放行")
    void returnAllowedAfterRed() {
        Fixture f = fixture("100", "1");
        issueRowInvoice(f, "100", lastMonth, "JX-890412-1");
        assertDecimal("100", payableInvoiced(f.payableId), "应付已全额开票");

        PurchaseReturn blocked = returnService.create(returnReq(f, "20"));
        // 冲减应付发生在审核时（create 只落单）
        BusinessException ex = assertThrows(BusinessException.class, () -> returnService.approve(blocked.getId()));
        assertTrue(ex.getMessage().contains("可冲减"), "应付被发票占满要拒：" + ex.getMessage());
        assertTrue(ex.getMessage().contains("红冲"), "提示里要指出红冲：" + ex.getMessage());
        assertDecimal("100", payableInvoiced(f.payableId), "退货审核被拒，应付已开票额不变");

        FinInvoice normal = invoiceMapper.selectOne(new LambdaQueryWrapper<FinInvoice>()
                .eq(FinInvoice::getDirection, "NORMAL"));
        FinInvoice red = invoiceService.createRed(redReq(normal.getId(), normal, "20"));
        invoiceService.issue(red.getId(), issueReq("HZ-890412-1", LocalDate.now()));
        assertDecimal("80", payableInvoiced(f.payableId), "红冲后已开票 80");

        PurchaseReturn ok = returnService.create(returnReq(f, "20"));
        assertNotNull(ok.getId(), "红冲后 20 元退货可以开单");
        assertDecimal("20", ok.getTotalAmount(), "退货金额 20");
        returnService.approve(ok.getId());
        assertEquals("APPROVED", jdbc.queryForObject("SELECT status FROM purchase_return WHERE id = ?",
                String.class, ok.getId()), "红冲后可冲减额度释放，退货审核通过");
    }

    @Test
    @DisplayName("销项红冲：应收已开票额回退（销项无行级累加，走 total 路径）")
    void outputRedDecreasesReceivableInvoiced() {
        jdbc.update("INSERT INTO fin_receivable (id, tenant_id, doc_no, customer_id, biz_type, biz_id, biz_no, "
                        + "amount, settled_amount, status, version, deleted, invoiced_amount) "
                        + "VALUES (?, 1, ?, ?, 'TEST_SALE', ?, ?, 100, 0, 'OPEN', 0, false, 0)",
                FAKE_RECEIVABLE, "YS-TEST-890413", CUSTOMER, FAKE_RECEIVABLE, "SD-TEST-890413");

        InvoiceCreateRequest req = new InvoiceCreateRequest();
        req.setInvoiceType("OUTPUT");
        req.setTargetId(FAKE_RECEIVABLE);
        req.setAmount(new BigDecimal("100"));
        FinInvoice normal = invoiceService.create(req);
        invoiceService.issue(normal.getId(), issueReq("XF-890413-1", lastMonth));
        assertDecimal("100", receivableInvoiced(FAKE_RECEIVABLE), "销项开票累加应收已开票额");

        RedInvoiceCreateRequest redReq = new RedInvoiceCreateRequest();
        redReq.setOriginalInvoiceId(normal.getId());
        FinInvoice red = invoiceService.createRed(redReq);
        assertDecimal("100", red.getAmount(), "总额票整单红冲沿用原票金额");
        assertTrue(red.getItems().isEmpty(), "原票没有明细行，红字也没有");
        invoiceService.issue(red.getId(), issueReq("HZ-890413-1", LocalDate.now()));
        assertDecimal("0", receivableInvoiced(FAKE_RECEIVABLE), "红冲后应收已开票额归零");
    }

    // ---------------- helpers ----------------

    private record Fixture(Long orderId, Long orderItemId, Long receiveId, Long receiveItemId, Long payableId) {}

    private Fixture fixture(String qty, String price) {
        PurchaseOrderRequest orderReq = new PurchaseOrderRequest();
        orderReq.setSupplierId(SUPPLIER);
        orderReq.setOrderDate(LocalDate.now());
        PurchaseOrderRequest.Item item = new PurchaseOrderRequest.Item();
        item.setMaterialId(MATERIAL);
        item.setQuantity(new BigDecimal(qty));
        item.setPrice(new BigDecimal(price));
        orderReq.setItems(List.of(item));
        PurchaseOrder order = orderService.create(orderReq);
        orderService.submit(order.getId());
        orderService.approve(order.getId());

        PurchaseOrderItem orderItem = orderItemMapper.selectList(new LambdaQueryWrapper<PurchaseOrderItem>()
                .eq(PurchaseOrderItem::getOrderId, order.getId())
                .orderByAsc(PurchaseOrderItem::getId)).get(0);

        ReceiveRequest receiveReq = new ReceiveRequest();
        receiveReq.setOrderId(order.getId());
        receiveReq.setWarehouseId(WAREHOUSE);
        receiveReq.setReceiveDate(LocalDate.now());
        ReceiveRequest.Item line = new ReceiveRequest.Item();
        line.setOrderItemId(orderItem.getId());
        line.setQuantity(new BigDecimal(qty));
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

    /** 行级开票并开票，返回已开票的正常票 */
    private FinInvoice issueRowInvoice(Fixture f, String qty, LocalDate invoiceDate, String invoiceNo) {
        InvoiceCreateRequest req = new InvoiceCreateRequest();
        req.setInvoiceType("INPUT");
        req.setTargetId(f.payableId);
        InvoiceItemRequest item = new InvoiceItemRequest();
        item.setReceiveItemId(f.receiveItemId);
        item.setQuantity(new BigDecimal(qty));
        req.setItems(List.of(item));
        FinInvoice invoice = invoiceService.create(req);
        invoiceService.issue(invoice.getId(), issueReq(invoiceNo, invoiceDate));
        return invoice;
    }

    /** 按原发票行做部分红冲（数量取自原行，单价沿用原行，金额由服务端算） */
    private RedInvoiceCreateRequest redReq(Long originalInvoiceId, FinInvoice original, String qty) {
        RedInvoiceCreateRequest req = new RedInvoiceCreateRequest();
        req.setOriginalInvoiceId(originalInvoiceId);
        List<FinInvoiceItem> items = invoiceService.detail(originalInvoiceId).getItems();
        if (items.isEmpty()) {
            req.setAmount(new BigDecimal(qty));
            return req;
        }
        RedInvoiceItemRequest item = new RedInvoiceItemRequest();
        item.setOriginalItemId(items.get(0).getId());
        item.setQuantity(new BigDecimal(qty));
        req.setItems(List.of(item));
        return req;
    }

    private PurchaseReturn createReturn(Fixture f, String qty) {
        return returnService.create(returnReq(f, qty));
    }

    private ReturnCreateRequest returnReq(Fixture f, String qty) {
        ReturnCreateRequest req = new ReturnCreateRequest();
        req.setSupplierId(SUPPLIER);
        req.setWarehouseId(WAREHOUSE);
        req.setReturnDate(LocalDate.now());
        req.setReturnReason("QUALITY");
        ReturnCreateRequest.Item line = new ReturnCreateRequest.Item();
        line.setReceiveItemId(f.receiveItemId);
        line.setQuantity(new BigDecimal(qty));
        req.setItems(List.of(line));
        return req;
    }

    private InvoiceIssueRequest issueReq(String invoiceNo, LocalDate invoiceDate) {
        InvoiceIssueRequest req = new InvoiceIssueRequest();
        req.setInvoiceNo(invoiceNo);
        req.setInvoiceDate(invoiceDate);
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

    private BigDecimal receivableInvoiced(Long receivableId) {
        return jdbc.queryForObject("SELECT COALESCE(invoiced_amount, 0) FROM fin_receivable WHERE id = ?",
                BigDecimal.class, receivableId);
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
            supplier.setCode("CN-TEST-SUP");
            supplier.setName("红字发票测试供应商");
            supplier.setStatus("ENABLED");
            supplier.setDeleted(false);
            supplierMapper.insert(supplier);
        }
        if (materialMapper.selectById(MATERIAL) == null) {
            BaseMaterial material = new BaseMaterial();
            material.setId(MATERIAL);
            material.setCode("CN-TEST-MAT");
            material.setName("红字发票测试物料");
            material.setUnit("PCS");
            material.setStatus("ENABLED");
            material.setDeleted(false);
            materialMapper.insert(material);
        }
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse warehouse = new BaseWarehouse();
            warehouse.setId(WAREHOUSE);
            warehouse.setCode("CN-TEST-WH");
            warehouse.setName("红字发票测试仓");
            warehouse.setStatus("ENABLED");
            warehouse.setDeleted(false);
            warehouseMapper.insert(warehouse);
        }
    }
}
