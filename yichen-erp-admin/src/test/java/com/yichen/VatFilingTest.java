package com.yichen;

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
import com.yichen.common.util.TaxMode;
import com.yichen.finance.constant.VoucherBizType;
import com.yichen.finance.dto.VatFilingView;
import com.yichen.finance.dto.VatRateRow;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.service.FinanceService;
import com.yichen.finance.service.VatFilingService;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.service.InventoryService;
import com.yichen.purchase.dto.PurchaseOrderRequest;
import com.yichen.purchase.dto.ReceiveRequest;
import com.yichen.purchase.dto.ReturnCreateRequest;
import com.yichen.purchase.entity.PurchaseOrder;
import com.yichen.purchase.entity.PurchaseOrderItem;
import com.yichen.purchase.entity.PurchaseReceive;
import com.yichen.purchase.entity.PurchaseReceiveItem;
import com.yichen.purchase.entity.PurchaseReturn;
import com.yichen.purchase.mapper.PurchaseOrderItemMapper;
import com.yichen.purchase.mapper.PurchaseReceiveItemMapper;
import com.yichen.purchase.service.PurchaseOrderService;
import com.yichen.purchase.service.PurchaseReceiveService;
import com.yichen.purchase.service.PurchaseReturnService;
import com.yichen.sales.dto.DeliveryRequest;
import com.yichen.sales.dto.SalesOrderRequest;
import com.yichen.sales.dto.SalesReturnCreateRequest;
import com.yichen.sales.entity.SalesDelivery;
import com.yichen.sales.entity.SalesDeliveryItem;
import com.yichen.sales.entity.SalesOrder;
import com.yichen.sales.entity.SalesOrderItem;
import com.yichen.sales.entity.SalesReturn;
import com.yichen.sales.mapper.SalesDeliveryItemMapper;
import com.yichen.sales.mapper.SalesOrderItemMapper;
import com.yichen.sales.service.SalesDeliveryService;
import com.yichen.sales.service.SalesOrderService;
import com.yichen.sales.service.SalesReturnService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M147 增值税申报底稿（设计见 {@code docs/vat-filing-design.md}）。
 *
 * <p>锁死的口径：
 * <ul>
 *   <li>D1 主表读账载（{@code 2221-01/02} 凭证行），附表读单据行，两者差额 {@code docDiff} 并列不抹平；</li>
 *   <li>D2 期间行不存在时照常出数，只标 {@code NONE}；</li>
 *   <li>D3 销项净 = 贷 − 借、进项净 = 借 − 贷，退货冲减</li>；
 *   <li>D4 应纳 = 销项净 − 进项净 − 上期留抵，负数即期末留抵；</li>
 *   <li>D5 {@code PERIOD_CLOSING} 不进申报数；</li>
 *   <li>D6 税率认行快照，未拆税历史行单列且税额恒 0。</li>
 * </ul>
 *
 * <p><b>第一个用例刻意复刻真机 2027-01 的四个数</b>（销项 260/退货 39、进项 325/退货 78），
 * 使「报表算出来的 221 / 247 / −26」与真机 SQL 手算的结论逐分一致——上线后拿页面跟真机对账不用再换算法。
 */
class VatFilingTest extends PostgresIntegrationTest {

    private static final Long CUSTOMER = 884701L;
    private static final Long SUPPLIER = 884702L;
    private static final Long MATERIAL = 884703L;
    private static final Long WH = 884704L;
    private static final BigDecimal RATE_13 = new BigDecimal("0.13");
    private static final String PERIOD = YearMonth.from(LocalDate.now()).toString();
    private static final AtomicLong BIZ_ID = new AtomicLong(9_147_000L);

    @Autowired private SalesOrderService salesOrderService;
    @Autowired private SalesDeliveryService deliveryService;
    @Autowired private SalesReturnService salesReturnService;
    @Autowired private PurchaseOrderService purOrderService;
    @Autowired private PurchaseReceiveService receiveService;
    @Autowired private PurchaseReturnService purReturnService;
    @Autowired private InventoryService inventoryService;
    @Autowired private FinanceService financeService;
    @Autowired private VatFilingService vatFilingService;

    @Autowired private SalesOrderItemMapper salesOrderItemMapper;
    @Autowired private SalesDeliveryItemMapper deliveryItemMapper;
    @Autowired private PurchaseOrderItemMapper purOrderItemMapper;
    @Autowired private PurchaseReceiveItemMapper receiveItemMapper;
    @Autowired private BaseCustomerMapper customerMapper;
    @Autowired private BaseSupplierMapper supplierMapper;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        as(1L);
        jdbc.update("DELETE FROM sales_return_item");
        jdbc.update("DELETE FROM sales_return");
        jdbc.update("DELETE FROM purchase_return_item");
        jdbc.update("DELETE FROM purchase_return");
        jdbc.update("DELETE FROM fin_receivable");
        jdbc.update("DELETE FROM fin_payable");
        jdbc.update("DELETE FROM fin_voucher_line");
        jdbc.update("DELETE FROM fin_voucher");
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
        jdbc.update("DELETE FROM inv_stock WHERE material_id = ?", MATERIAL);
        jdbc.update("DELETE FROM inv_transaction WHERE material_id = ?", MATERIAL);
        seedBaseData();
        // base_material 跨用例不清：税率必须回到 13%，否则「行快照」用例之间互相污染（坑 74 同源）
        jdbc.update("UPDATE base_material SET tax_rate = ? WHERE id = ?", RATE_13, MATERIAL);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    // ------------------------------------------------------------ 1 真机复刻

    @Test
    @DisplayName("真机 2027-01 复刻：销项 260/退货 39 → 净 221；进项 325/退货 78 → 净 247；应纳 −26 即留抵 26")
    void realMachineJanuaryFigures() {
        Long sd = salesDelivery("200", "10.00");   // 净 2000、税 260
        salesReturn(sd, "30");                     // 净 −300、税 −39
        Long pr = purchaseReceive("250", "10.00"); // 净 2500、税 325
        purchaseReturn(pr, "60");                  // 净 −600、税 −78

        VatFilingView view = vatFilingService.view(PERIOD);

        assertMoney("260.0000", view.getOutputTax(), "销项税额（2221-02 贷）");
        assertMoney("39.0000", view.getOutputReverse(), "销项冲减（退货借方）");
        assertMoney("221.0000", view.getOutputNet(), "销项净额 260 − 39");
        assertMoney("325.0000", view.getInputTax(), "进项税额（2221-01 借）");
        assertMoney("78.0000", view.getInputReverse(), "进项冲减（退货贷方）");
        assertMoney("247.0000", view.getInputNet(), "进项净额 325 − 78");
        assertMoney("0", view.getOpeningCredit(), "本期无上期留抵");
        assertMoney("-26.0000", view.getPayable(), "应纳 = 221 − 247 = −26");
        assertMoney("26.0000", view.getClosingCredit(), "负数应纳即期末留抵 26（判据 7）");
        assertTrue(view.getDocConsistent(), "账载与单据应一致：" + view.getDocDiffOutput() + "/" + view.getDocDiffInput());
        assertEquals(PERIOD, view.getPeriod());
    }

    @Test
    @DisplayName("全额退货后销项净额为 0，不出现负零、不抛异常（D3）")
    void fullReturnMakesZero() {
        Long sd = salesDelivery("100", "10.00");  // 税 130
        salesReturn(sd, "100");                    // 税 −130
        VatFilingView view = vatFilingService.view(PERIOD);
        assertMoney("0", view.getOutputNet(), "全额退货后销项净额为 0，不得为负零或抛异常");
        assertMoney("0", view.getClosingCredit(), "零应纳没有留抵");
    }

    // ------------------------------------------------------------ 2 留抵与期间

    @Test
    @DisplayName("上期进项未抵完 → 本期 openingCredit 接上，应纳变负（D4，方向不能写反）")
    void openingCreditCarriesForward() {
        LocalDate lastMonth = LocalDate.now().minusMonths(1);
        post(VoucherBizType.PURCHASE_RECEIVE, lastMonth, "上月进项",
                entry("上月进项", "2221-01", "100", "0"),
                entry("上月进项", "2202", "0", "100"));

        VatFilingView view = vatFilingService.view(PERIOD);
        assertMoney("0", view.getOutputNet(), "本期无销售");
        assertMoney("0", view.getInputNet(), "本期无采购");
        assertMoney("100.0000", view.getOpeningCredit(), "上期留抵必须接上");
        assertMoney("-100.0000", view.getPayable(), "应纳 = 0 − 0 − 100");
        assertMoney("100.0000", view.getClosingCredit(), "留抵继续往后带");
    }

    @Test
    @DisplayName("期间行不存在也能出数（D2）：状态 NONE / OPEN / CLOSED 三态")
    void periodStatusDoesNotBlock() {
        salesDelivery("100", "10.00");
        assertEquals("NONE", vatFilingService.view(PERIOD).getPeriodStatus(), "2027-01 这类无期间记录应为 NONE");

        jdbc.update("INSERT INTO fin_period (id, tenant_id, period, status, version, created_time, updated_time, deleted) "
                + "VALUES (?, 1, ?, 'OPEN', 0, now(), now(), FALSE)", BIZ_ID.incrementAndGet(), PERIOD);
        assertEquals("OPEN", vatFilingService.view(PERIOD).getPeriodStatus());

        jdbc.update("UPDATE fin_period SET status = 'CLOSED' WHERE period = ?", PERIOD);
        VatFilingView closed = vatFilingService.view(PERIOD);
        assertEquals("CLOSED", closed.getPeriodStatus());
        assertMoney("130.0000", closed.getOutputNet(), "已关账期间照样出数（报表不是账务）");
    }

    @Test
    @DisplayName("期间格式非法报参数错误；空期间全 0 不报错")
    void periodValidation() {
        BusinessException ex = assertThrows(BusinessException.class, () -> vatFilingService.view("2027-13"));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("yyyy-MM"), ex.getMessage());

        VatFilingView empty = vatFilingService.view("1999-01");
        assertMoney("0", empty.getOutputNet());
        assertMoney("0", empty.getInputNet());
        assertTrue(empty.getRows().isEmpty(), "没有业务就没有税率档");
    }

    // ------------------------------------------------------------ 3 附表与历史行

    @Test
    @DisplayName("附表税率认行快照：事后改物料税率不影响已出库行的档位（D6）")
    void rateRowsUseLineSnapshot() {
        salesDelivery("100", "10.00");            // 行快照 13%
        jdbc.update("UPDATE base_material SET tax_rate = 0.06 WHERE id = ?", MATERIAL);

        VatFilingView view = vatFilingService.view(PERIOD);
        assertEquals(1, view.getRows().size(), "只有一档");
        VatRateRow row = view.getRows().get(0);
        assertEquals("OUTPUT", row.getDirection());
        assertMoney("0.1300", row.getTaxRate(), "税率取行快照 13%，不是物料当前 6%");
        assertMoney("130.0000", row.getTaxAmount());
        assertMoney("1000.0000", row.getNetAmount());
    }

    @Test
    @DisplayName("未拆税历史行单列清单、税额恒 0，不进任何税率档（D6 + 坑 267 的整体置空造数）")
    void historyRowsListedNotCounted() {
        salesDelivery("100", "10.00");
        // 造「历史行」的完整形状：三列一起置空（只置一列会走进有税率分支，坑 267）
        jdbc.update("UPDATE sales_delivery_item SET tax_rate = NULL, net_amount = NULL, tax_amount = NULL "
                + "WHERE delivery_id IN (SELECT id FROM sales_delivery WHERE customer_id = ?)", CUSTOMER);

        VatFilingView view = vatFilingService.view(PERIOD);
        assertMoney("130.0000", view.getOutputNet(), "主表读账载，不受单据行置空影响");
        assertEquals(0, view.getRows().size(), "没有税率档");
        assertEquals(1, view.getHistoryRows().size(), "一条历史行清单");
        assertEquals("SD", view.getHistoryRows().get(0).getDocType());
        assertEquals(1, view.getHistoryCount());
        assertMoney("1130.0000", view.getHistoryAmount(), "只报金额，不报税额");
        assertFalse(view.getDocConsistent(), "单据没税、账上有 130 → 差额必须暴露出来（D1）");
        assertMoney("130.0000", view.getDocDiffOutput(), "账载 130 − 附表 0 = 130");
    }

    @Test
    @DisplayName("判据 8：附表各税率档税额合计 == 主表净额（电子商务两种切法自证）")
    void rateRowsSumEqualsMainTable() {
        Long sd = salesDelivery("200", "10.00");   // 260
        salesReturn(sd, "30");                     // −39
        Long pr = purchaseReceive("250", "10.00"); // 325
        purchaseReturn(pr, "60");                  // −78

        VatFilingView view = vatFilingService.view(PERIOD);
        BigDecimal outSum = view.getRows().stream().filter(r -> "OUTPUT".equals(r.getDirection()))
                .map(VatRateRow::getTaxAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal inSum = view.getRows().stream().filter(r -> "INPUT".equals(r.getDirection()))
                .map(VatRateRow::getTaxAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertMoney("221.0000", outSum, "销项各税率档合计");
        assertMoney("247.0000", inSum, "进项各税率档合计");
        assertMoney(view.getOutputNet().toPlainString(), outSum, "销项：附表合计 == 主表");
        assertMoney(view.getInputNet().toPlainString(), inSum, "进项：附表合计 == 主表");
    }

    // ------------------------------------------------------------ 4 排除与差额

    @Test
    @DisplayName("期末结转凭证不进申报数（D5）：PERIOD_CLOSING 借 2221-02 不冲减销项")
    void closingVoucherExcluded() {
        salesDelivery("100", "10.00");
        post(VoucherBizType.PERIOD_CLOSING, LocalDate.now(), "月末转出未交增值税",
                entry("转出未交增值税", "2221-02", "130", "0"),
                entry("转出未交增值税", "1122", "0", "130"));

        VatFilingView view = vatFilingService.view(PERIOD);
        assertMoney("130.0000", view.getOutputNet(), "结转凭证不许把销项冲成 0");
        assertMoney("0", view.getOutputReverse(), "结转不是退货冲减");
    }

    @Test
    @DisplayName("手工调账凭证让 docDiff 变大（D1）：差额是诊断信号，不是要抹平的误差")
    void manualVoucherShowsInDocDiff() {
        salesDelivery("100", "10.00");    // 单据 130、账载 130
        post(VoucherBizType.MANUAL_ADJUST, LocalDate.now(), "手工调整销项",
                entry("手工调整", "2221-02", "10", "0"),
                entry("手工调整", "1122", "0", "10"));

        VatFilingView view = vatFilingService.view(PERIOD);
        assertMoney("120.0000", view.getOutputNet(), "账载 130 − 10");
        assertMoney("-10.0000", view.getDocDiffOutput(), "账载 120 − 单据 130");
        assertFalse(view.getDocConsistent(), "有差额就不能说一致");
    }

    // ------------------------------------------------------------ helpers

    private void assertMoney(String expected, BigDecimal actual, String label) {
        assertNotNull(actual, label + " 不应为 null");
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                label + " 期望 " + expected + "，实际 " + actual.toPlainString());
    }

    private void assertMoney(String expected, BigDecimal actual) {
        assertMoney(expected, actual, "金额");
    }

    /** 价外销售出库：qty × price 净价 @13%，返回出库单 id */
    private Long salesDelivery(String qty, String price) {
        SalesOrderRequest req = new SalesOrderRequest();
        req.setCustomerId(CUSTOMER);
        req.setOrderDate(LocalDate.now());
        req.setTaxMode(TaxMode.EXCLUSIVE);
        SalesOrderRequest.Item line = new SalesOrderRequest.Item();
        line.setMaterialId(MATERIAL);
        line.setQuantity(new BigDecimal(qty));
        line.setPrice(new BigDecimal(price));
        line.setTaxRate(RATE_13);
        req.setItems(List.of(line));
        SalesOrder order = salesOrderService.create(req);
        salesOrderService.submit(order.getId());
        salesOrderService.approve(order.getId());
        SalesOrderItem orderItem = salesOrderItemMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<SalesOrderItem>()
                        .eq(SalesOrderItem::getOrderId, order.getId())
                        .orderByAsc(SalesOrderItem::getId)).get(0);

        DeliveryRequest dr = new DeliveryRequest();
        dr.setOrderId(order.getId());
        dr.setWarehouseId(WH);
        dr.setDeliveryDate(LocalDate.now());
        DeliveryRequest.Item dl = new DeliveryRequest.Item();
        dl.setOrderItemId(orderItem.getId());
        dl.setQuantity(new BigDecimal(qty));
        dr.setItems(List.of(dl));
        SalesDelivery delivery = deliveryService.create(dr);
        deliveryService.approve(delivery.getId());
        return delivery.getId();
    }

    private Long salesReturn(Long deliveryId, String qty) {
        SalesDeliveryItem item = deliveryItemMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<SalesDeliveryItem>()
                        .eq(SalesDeliveryItem::getDeliveryId, deliveryId)
                        .orderByAsc(SalesDeliveryItem::getId)).get(0);
        SalesReturnCreateRequest req = new SalesReturnCreateRequest();
        req.setDeliveryId(deliveryId);
        req.setReturnDate(LocalDate.now());
        req.setReturnReason("QUALITY");
        SalesReturnCreateRequest.Item line = new SalesReturnCreateRequest.Item();
        line.setDeliveryItemId(item.getId());
        line.setQuantity(new BigDecimal(qty));
        req.setItems(new ArrayList<>(List.of(line)));
        SalesReturn ret = salesReturnService.create(req);
        salesReturnService.approve(ret.getId());
        return ret.getId();
    }

    private Long purchaseReceive(String qty, String price) {
        PurchaseOrderRequest req = new PurchaseOrderRequest();
        req.setSupplierId(SUPPLIER);
        req.setOrderDate(LocalDate.now());
        req.setTaxMode(TaxMode.EXCLUSIVE);
        PurchaseOrderRequest.Item line = new PurchaseOrderRequest.Item();
        line.setMaterialId(MATERIAL);
        line.setQuantity(new BigDecimal(qty));
        line.setPrice(new BigDecimal(price));
        line.setTaxRate(RATE_13);
        req.setItems(List.of(line));
        PurchaseOrder order = purOrderService.create(req);
        purOrderService.submit(order.getId());
        purOrderService.approve(order.getId());
        PurchaseOrderItem orderItem = purOrderItemMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<PurchaseOrderItem>()
                        .eq(PurchaseOrderItem::getOrderId, order.getId())
                        .orderByAsc(PurchaseOrderItem::getId)).get(0);

        ReceiveRequest rr = new ReceiveRequest();
        rr.setOrderId(order.getId());
        rr.setWarehouseId(WH);
        rr.setReceiveDate(LocalDate.now());
        ReceiveRequest.Item rl = new ReceiveRequest.Item();
        rl.setOrderItemId(orderItem.getId());
        rl.setQuantity(new BigDecimal(qty));
        rr.setItems(List.of(rl));
        PurchaseReceive receive = receiveService.create(rr);
        receiveService.approve(receive.getId());
        return receive.getId();
    }

    private Long purchaseReturn(Long receiveId, String qty) {
        PurchaseReceiveItem item = receiveItemMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<PurchaseReceiveItem>()
                        .eq(PurchaseReceiveItem::getReceiveId, receiveId)
                        .orderByAsc(PurchaseReceiveItem::getId)).get(0);
        ReturnCreateRequest req = new ReturnCreateRequest();
        req.setSupplierId(SUPPLIER);
        req.setWarehouseId(WH);
        req.setReturnDate(LocalDate.now());
        req.setReturnReason("QUALITY");
        ReturnCreateRequest.Item line = new ReturnCreateRequest.Item();
        line.setReceiveItemId(item.getId());
        line.setQuantity(new BigDecimal(qty));
        req.setItems(List.of(line));
        PurchaseReturn ret = purReturnService.create(req);
        purReturnService.approve(ret.getId());
        return ret.getId();
    }

    private void post(VoucherBizType bizType, LocalDate date, String remark, VoucherPostRequest.Line... lines) {
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(bizType.name());
        req.setBizId(BIZ_ID.incrementAndGet());
        req.setBizNo("M147-" + req.getBizId());
        req.setVoucherDate(date);
        req.setRemark(remark);
        req.setLines(List.of(lines));
        financeService.post(req);
    }

    private VoucherPostRequest.Line entry(String summary, String subject, String debit, String credit) {
        VoucherPostRequest.Line l = new VoucherPostRequest.Line();
        l.setSummary(summary);
        l.setSubjectCode(subject);
        l.setDebitAmount(new BigDecimal(debit));
        l.setCreditAmount(new BigDecimal(credit));
        return l;
    }

    private void as(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId, null,
                        List.of(new SimpleGrantedAuthority("sales:order"),
                                new SimpleGrantedAuthority("purchase:order"),
                                new SimpleGrantedAuthority("fin:report"))));
    }

    private void seedBaseData() {
        if (customerMapper.selectById(CUSTOMER) == null) {
            BaseCustomer customer = new BaseCustomer();
            customer.setId(CUSTOMER);
            customer.setCode("VF-CUS");
            customer.setName("申报底稿测试客户");
            customer.setStatus("ENABLED");
            customer.setDeleted(false);
            customerMapper.insert(customer);
        }
        if (supplierMapper.selectById(SUPPLIER) == null) {
            BaseSupplier supplier = new BaseSupplier();
            supplier.setId(SUPPLIER);
            supplier.setCode("VF-SUP");
            supplier.setName("申报底稿测试供应商");
            supplier.setStatus("ENABLED");
            supplier.setDeleted(false);
            supplierMapper.insert(supplier);
        }
        if (materialMapper.selectById(MATERIAL) == null) {
            BaseMaterial material = new BaseMaterial();
            material.setId(MATERIAL);
            material.setCode("VF-MAT");
            material.setName("申报底稿测试物料 13%");
            material.setUnit("PCS");
            material.setStatus("ENABLED");
            material.setDeleted(false);
            material.setTaxRate(RATE_13);
            materialMapper.insert(material);
        }
        if (warehouseMapper.selectById(WH) == null) {
            BaseWarehouse warehouse = new BaseWarehouse();
            warehouse.setId(WH);
            warehouse.setCode("VF-WH");
            warehouse.setName("申报底稿测试仓");
            warehouse.setStatus("ENABLED");
            warehouse.setDeleted(false);
            warehouseMapper.insert(warehouse);
        }
        BigDecimal onHand = jdbc.queryForObject(
                "SELECT COALESCE(SUM(quantity), 0) FROM inv_stock WHERE material_id = ?", BigDecimal.class, MATERIAL);
        if (onHand == null || onHand.compareTo(new BigDecimal("1000")) < 0) {
            inventoryService.increase(MATERIAL, WH, new BigDecimal("1000"), new BigDecimal("10"),
                    "PUR_IN", "M147-TEST", 1L, "M147-INIT");
        }
    }
}
