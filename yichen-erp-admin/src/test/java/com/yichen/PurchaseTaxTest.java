package com.yichen;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.PeriodCloseCheck;
import com.yichen.common.util.TaxSplit;
import com.yichen.finance.dto.BalanceSheetView;
import com.yichen.finance.dto.PeriodCloseCheckItemView;
import com.yichen.finance.dto.PeriodCloseCheckView;
import com.yichen.finance.entity.FinPayable;
import com.yichen.finance.mapper.FinPayableMapper;
import com.yichen.finance.service.BalanceSheetService;
import com.yichen.finance.service.FinanceService;
import com.yichen.finance.service.PeriodCloseChecklistService;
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
import com.yichen.report.dto.ValuationResponse;
import com.yichen.report.service.InventoryCostService;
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

import static org.junit.jupiter.api.Assertions.*;

/**
 * M144 增值税一期：采购进项税与价税分离（设计见 docs/vat-input-tax-design.md）。
 *
 * <p>锁死的口径：
 * <ul>
 *   <li>D4 <b>价内拆分</b>：{@code net = round(amount/(1+rate),4)}、{@code tax = amount − net}，
 *       两者相加恒等于 {@code amount}（用 {@code amount×rate} 会留 1 分尾差，凭证不平）；</li>
 *   <li>D3 {@code amount} 语义不变（含税合计），应付/结算/账龄/资金计划仍用它——所以历史链路一行不改；</li>
 *   <li>D5 入库凭证三行：借 1405 净额 / 借 2221-01 税额 / 贷 2202 合计；税率为 0 时只有两行；</li>
 *   <li>D2/D13 税率是<b>快照</b>：订单行、入库行、退货行各自继承上一层，不重取物料当前值；</li>
 *   <li>D9 存货成本从本期起为<b>净额</b>（入库单价 = 净额 ÷ 数量），否则 1405 与入库凭证差一个税点；</li>
 *   <li>D10 关账检查 {@code TAX_SPLIT_INCONSISTENT}（WARN）：能红能绿，历史 NULL 行不算错。</li>
 * </ul>
 */
class PurchaseTaxTest extends PostgresIntegrationTest {

    private static final Long SUPPLIER = 884301L;
    private static final Long MATERIAL = 884302L;          // 有税率 13%
    private static final Long MATERIAL_ZERO = 884303L;     // 无税率（未维护）
    private static final Long WAREHOUSE = 884304L;
    private static final BigDecimal RATE_13 = new BigDecimal("0.13");

    @Autowired private PurchaseOrderService orderService;
    @Autowired private PurchaseReceiveService receiveService;
    @Autowired private PurchaseReturnService returnService;
    @Autowired private FinanceService financeService;
    @Autowired private BalanceSheetService balanceSheetService;
    @Autowired private PeriodCloseChecklistService checklistService;
    @Autowired private InventoryCostService costService;

    @Autowired private PurchaseOrderItemMapper orderItemMapper;
    @Autowired private FinPayableMapper payableMapper;
    @Autowired private BaseSupplierMapper supplierMapper;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        as(1L);
        jdbc.update("DELETE FROM purchase_return_item");
        jdbc.update("DELETE FROM purchase_return");
        jdbc.update("DELETE FROM fin_payable");
        jdbc.update("DELETE FROM fin_voucher_line");
        jdbc.update("DELETE FROM fin_voucher");
        jdbc.update("DELETE FROM purchase_receive_item WHERE receive_id IN "
                + "(SELECT id FROM purchase_receive WHERE supplier_id = ?)", SUPPLIER);
        jdbc.update("DELETE FROM purchase_receive WHERE supplier_id = ?", SUPPLIER);
        jdbc.update("DELETE FROM purchase_order_item WHERE order_id IN "
                + "(SELECT id FROM purchase_order WHERE supplier_id = ?)", SUPPLIER);
        jdbc.update("DELETE FROM purchase_order WHERE supplier_id = ?", SUPPLIER);
        jdbc.update("DELETE FROM inv_transaction WHERE material_id IN (?, ?)", MATERIAL, MATERIAL_ZERO);
        jdbc.update("DELETE FROM inv_stock WHERE material_id IN (?, ?)", MATERIAL, MATERIAL_ZERO);
        jdbc.update("DELETE FROM inv_stock_daily WHERE material_id IN (?, ?)", MATERIAL, MATERIAL_ZERO);
        seedBaseData();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    // ------------------------------------------------------------ 1 拆分算术

    @Test
    @DisplayName("价内拆分：113@13% → 100/13；99.99@13% 也满足 net+tax=合计；税率 0 与 null 不产生税额")
    void taxSplitKeepsGrossInvariant() {
        TaxSplit.Split exact = TaxSplit.of(new BigDecimal("113.00"), RATE_13);
        assertEquals(0, new BigDecimal("100.0000").compareTo(exact.net()), "净额 = 113/1.13");
        assertEquals(0, new BigDecimal("13.0000").compareTo(exact.tax()), "税额 = 合计 − 净额");

        // 尾差用例：改用 amount×rate 会得到 13.00 ≠ 12.9987，凭证差 1 分（R1 反向验证打的就是这条）
        BigDecimal odd = new BigDecimal("99.99");
        TaxSplit.Split tail = TaxSplit.of(odd, RATE_13);
        assertEquals(0, odd.compareTo(tail.net().add(tail.tax())), "净额 + 税额必须恒等于合计");
        assertEquals(0, new BigDecimal("11.5033").compareTo(tail.tax()), "税额由减法得出，不是乘法");

        TaxSplit.Split zero = TaxSplit.of(new BigDecimal("1000"), BigDecimal.ZERO);
        assertEquals(0, new BigDecimal("1000.0000").compareTo(zero.net()));
        assertEquals(0, BigDecimal.ZERO.compareTo(zero.tax()), "税率 0 不产生税额，凭证只有两行");
        assertFalse(zero.hasTax());

        TaxSplit.Split nullRate = TaxSplit.of(new BigDecimal("1000"), null);
        assertEquals(0, BigDecimal.ZERO.compareTo(nullRate.tax()), "税率 null 等同 0（物料未维护不拦业务）");
        assertEquals(0, BigDecimal.ZERO.compareTo(TaxSplit.rateOf(null)), "rateOf(null) = 0");
    }

    @Test
    @DisplayName("历史行兜底：net/tax 为 null 时「税 0、净额 = 合计」；两列都有但对不上则直接抛")
    void legacyRowFallsBackToZeroTax() {
        TaxSplit.Split legacy = TaxSplit.ofRow(new BigDecimal("1130"), null, null);
        assertEquals(0, new BigDecimal("1130.0000").compareTo(legacy.net()), "V108 之前的行净额就是合计");
        assertEquals(0, BigDecimal.ZERO.compareTo(legacy.tax()));

        TaxSplit.Split split = TaxSplit.ofRow(new BigDecimal("1130"), new BigDecimal("1000"), new BigDecimal("130"));
        assertEquals(0, new BigDecimal("130").compareTo(split.tax()));

        assertThrows(IllegalStateException.class,
                () -> TaxSplit.ofRow(new BigDecimal("1130"), new BigDecimal("1000"), new BigDecimal("100")),
                "写入点自己拆错时必须显式冒出来，不能静默按兜底算");
    }

    // ------------------------------------------------------------ 2 订单行快照

    @Test
    @DisplayName("订单行快照物料税率：amount 仍含税，net/tax 按价内拆分落库（D2/D3）")
    void orderSnapshotsMaterialRate() {
        PurchaseOrder order = order("100", "11.30", null, MATERIAL);
        PurchaseOrderItem item = firstItem(order.getId());

        assertEquals(0, RATE_13.compareTo(item.getTaxRate()), "税率取物料默认 13%");
        assertEquals(0, new BigDecimal("1130.0000").compareTo(item.getAmount()), "amount 语义不变（含税合计）");
        assertEquals(0, new BigDecimal("1000.0000").compareTo(item.getNetAmount()), "net = 1130/1.13");
        assertEquals(0, new BigDecimal("130.0000").compareTo(item.getTaxAmount()), "tax = 1130 − 1000");
        assertEquals(0, new BigDecimal("1130").compareTo(orderService.detail(order.getId()).getOrder().getTotalAmount()),
                "订单合计仍是含税，采购台账与报价不变");
    }

    @Test
    @DisplayName("请求显式税率优先（同物料不同供应商税目不同），越界税率在入口报 10001")
    void orderExplicitRateWinsAndRangeChecked() {
        PurchaseOrder order = order("10", "11.30", new BigDecimal("0.09"), MATERIAL);
        PurchaseOrderItem item = firstItem(order.getId());
        assertEquals(0, new BigDecimal("0.0900").compareTo(item.getTaxRate()), "传了就用传的");

        BusinessException e = assertThrows(BusinessException.class,
                () -> order("10", "11.30", new BigDecimal("1.5"), MATERIAL));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("税率"), e.getMessage());
    }

    @Test
    @DisplayName("物料事后改税率不影响已存订单行与入库行（快照，D2/判据 9）")
    void materialRateChangeDoesNotTouchExistingRows() {
        PurchaseOrder order = order("100", "11.30", null, MATERIAL);
        setMaterialRate(MATERIAL, new BigDecimal("0.06"));

        PurchaseOrderItem item = firstItem(order.getId());
        assertEquals(0, RATE_13.compareTo(item.getTaxRate()), "订单行仍是下单时的 13%");

        PurchaseReceive receive = receive(order.getId(), "100");
        receiveService.approve(receive.getId());
        Map<String, Object> line = jdbc.queryForMap(
                "SELECT tax_rate, net_amount, tax_amount FROM purchase_receive_item WHERE receive_id = ?",
                receive.getId());
        assertEquals(0, RATE_13.compareTo((BigDecimal) line.get("tax_rate")),
                "入库行继承订单行 13%，不重取物料当前 6%");
        assertEquals(0, new BigDecimal("130.0000").compareTo((BigDecimal) line.get("tax_amount")));
    }

    // ------------------------------------------------------------ 3 入库凭证与成本

    @Test
    @DisplayName("入库凭证三行：借 1405 1000 / 借 2221-01 130 / 贷 2202 1130；应付 amount 不变、net/tax 拆分落库")
    void receiveVoucherSplitsTax() {
        PurchaseOrder order = order("100", "11.30", null, MATERIAL);
        PurchaseReceive receive = receive(order.getId(), "100");
        receiveService.approve(receive.getId());

        long voucherId = voucherId("PURCHASE_RECEIVE");
        assertLines(voucherId, Map.of("1405", "1000", "2221-01", "130", "2202", "-1130"));

        FinPayable payable = payable(receive.getId());
        assertEquals(0, new BigDecimal("1130").compareTo(payable.getAmount()), "含税合计：结算/账龄/资金计划都用它");
        assertEquals(0, new BigDecimal("1000").compareTo(payable.getNetAmount()));
        assertEquals(0, new BigDecimal("130").compareTo(payable.getTaxAmount()));
    }

    @Test
    @DisplayName("存货成本按净额入账：结存单价 10、估值 1000 与 1405 余额相等（判据 8，容差 0.01）")
    void inventoryCostIsNetAmount() {
        PurchaseOrder order = order("100", "11.30", null, MATERIAL);
        PurchaseReceive receive = receive(order.getId(), "100");
        receiveService.approve(receive.getId());

        BigDecimal costPrice = jdbc.queryForObject(
                "SELECT cost_price FROM inv_stock WHERE material_id = ? AND warehouse_id = ?",
                BigDecimal.class, MATERIAL, WAREHOUSE);
        assertEquals(0, new BigDecimal("10").compareTo(costPrice), "入库单价 = 1130/1.13/100 = 10，不是 11.30");

        ValuationResponse valuation = costService.valuation(LocalDate.now(), WAREHOUSE, MATERIAL);
        assertEquals(0, new BigDecimal("1000").compareTo(valuation.getTotalAmount()), "库存台账金额 1000");

        BigDecimal gl = financeService.subjectBalance(null, LocalDate.now()).stream()
                .filter(r -> "1405".equals(r.getSubjectCode()))
                .map(r -> r.getBalance() == null ? BigDecimal.ZERO : r.getBalance())
                .findFirst().orElse(BigDecimal.ZERO);
        assertEquals(0, new BigDecimal("1000").compareTo(gl), "1405 总账 = 1000，账实一致");
    }

    @Test
    @DisplayName("无税率物料：凭证只有两行（1405 / 2202），应付 net=amount、tax=0")
    void zeroRateMaterialProducesTwoLines() {
        PurchaseOrder order = order("100", "11.30", null, MATERIAL_ZERO);
        PurchaseReceive receive = receive(order.getId(), "100");
        receiveService.approve(receive.getId());

        assertLines(voucherId("PURCHASE_RECEIVE"), Map.of("1405", "1130", "2202", "-1130"));

        FinPayable payable = payable(receive.getId());
        assertEquals(0, new BigDecimal("1130").compareTo(payable.getAmount()));
        assertEquals(0, BigDecimal.ZERO.compareTo(payable.getTaxAmount()), "未维护税率 = 不征税");
    }

    // ------------------------------------------------------------ 4 退货反向

    @Test
    @DisplayName("退货按入库行税率冲回进项税：借 2202 339 / 贷 1405 300 / 贷 2221-01 39，物料改税率不影响")
    void returnReversesTaxAtReceiveRate() {
        PurchaseOrder order = order("100", "11.30", null, MATERIAL);
        PurchaseReceive receive = receive(order.getId(), "100");
        receiveService.approve(receive.getId());
        // 退货前把物料税率改成 6%：退货必须仍按入库行的 13%（R5 反向验证打的就是这条）
        setMaterialRate(MATERIAL, new BigDecimal("0.06"));

        PurchaseReturn ret = returnOf(receive.getId(), "30");
        assertEquals(0, RATE_13.compareTo(
                        jdbc.queryForObject("SELECT tax_rate FROM purchase_return_item WHERE return_id = ?",
                                BigDecimal.class, ret.getId())),
                "退货行继承入库行 13%");

        returnService.approve(ret.getId());
        assertLines(voucherId("PURCHASE_RETURN"), Map.of("2202", "339", "1405", "-300", "2221-01", "-39"));

        assertEquals(0, new BigDecimal("791").compareTo(payable(receive.getId()).getAmount()), "应付冲减含税 339");
    }

    @Test
    @DisplayName("退货成本按净单价减，结存单价不漂（原价进原价出）")
    void returnKeepsStockCostStable() {
        PurchaseOrder order = order("100", "11.30", null, MATERIAL);
        PurchaseReceive receive = receive(order.getId(), "100");
        receiveService.approve(receive.getId());

        PurchaseReturn ret = returnOf(receive.getId(), "30");
        returnService.approve(ret.getId());

        BigDecimal costPrice = jdbc.queryForObject(
                "SELECT cost_price FROM inv_stock WHERE material_id = ? AND warehouse_id = ?",
                BigDecimal.class, MATERIAL, WAREHOUSE);
        assertEquals(0, new BigDecimal("10").compareTo(costPrice), "退 30 件后结存单价仍 10");
        BigDecimal qty = jdbc.queryForObject(
                "SELECT quantity FROM inv_stock WHERE material_id = ? AND warehouse_id = ?",
                BigDecimal.class, MATERIAL, WAREHOUSE);
        assertEquals(0, new BigDecimal("70").compareTo(qty), "库存 70");
    }

    @Test
    @DisplayName("退货同步回减应付的净额与税额：净 + 税必须仍等于含税金额")
    void returnSyncsPayableNetAndTax() {
        PurchaseOrder order = order("100", "11.30", null, MATERIAL);
        PurchaseReceive receive = receive(order.getId(), "100");
        receiveService.approve(receive.getId());

        PurchaseReturn ret = returnOf(receive.getId(), "30");
        returnService.approve(ret.getId());

        FinPayable ap = payable(receive.getId());
        assertEquals(0, new BigDecimal("791").compareTo(ap.getAmount()), "含税应付冲到 791");
        // 真机验收发现的漏洞：只冲 amount 不冲 net/tax，会让 net + tax = 1130 ≠ 791，
        // 关账检查把每张被退过货的入库单都报成 TAX_SPLIT_INCONSISTENT
        assertEquals(0, new BigDecimal("700").compareTo(ap.getNetAmount()), "净额同步冲到 700");
        assertEquals(0, new BigDecimal("91").compareTo(ap.getTaxAmount()), "税额同步冲到 91");
        assertEquals(0, ap.getNetAmount().add(ap.getTaxAmount()).compareTo(ap.getAmount()),
                "净额 + 税额必须仍等于含税金额");
        assertTrue(taxSplitItem().isPassed(), "退货后价税分离检查不得误报");
    }

    // ------------------------------------------------------------ 5 报表与关账检查

    @Test
    @DisplayName("资负表「应交税费」认 2221 子科目：入库后 130 出现在这一行，且表仍平衡")
    void balanceSheetIncludesTaxSubSubjects() {
        PurchaseOrder order = order("100", "11.30", null, MATERIAL);
        PurchaseReceive receive = receive(order.getId(), "100");
        receiveService.approve(receive.getId());

        BalanceSheetView view = balanceSheetService.build(LocalDate.now());
        assertTrue(view.getBalanced(), "diff=" + view.getDiff());
        // 负债行按「贷 − 借」列示：进项税是借方余额，所以这里显示 -130（与既有「负债借方余额为负」的约定一致）
        assertEquals(0, new BigDecimal("-130").compareTo(amount(view, "应交税费")),
                "2221-01 进项税必须并进「应交税费」行，否则这一行是 0、负债合计会多出 130；实际="
                        + amount(view, "应交税费").toPlainString());
        assertEquals(0, new BigDecimal("1000").compareTo(amount(view, "存货")), "存货按净额 1000");
    }

    @Test
    @DisplayName("关账检查 TAX_SPLIT_INCONSISTENT：正常数据通过；篡改一行 net 后变红（WARN 可放行）")
    void taxSplitCheckTurnsRedOnTamperedRow() {
        PurchaseOrder order = order("100", "11.30", null, MATERIAL);
        PurchaseReceive receive = receive(order.getId(), "100");
        receiveService.approve(receive.getId());

        PeriodCloseCheckItemView green = taxSplitItem();
        assertTrue(green.isPassed(), "正常写入的拆分必然一致：" + green.getSummary());
        assertEquals("WARN", green.getSeverity());

        // 直接把净额改多 1 分：模拟「绕过服务改库 / 新链路自己拆」
        jdbc.update("UPDATE purchase_receive_item SET net_amount = net_amount + 1 WHERE receive_id = ?",
                receive.getId());

        PeriodCloseCheckItemView red = taxSplitItem();
        assertFalse(red.isPassed(), "拆分对不上必须显性报出来");
        assertTrue(red.getSummary().contains("1"), red.getSummary());
    }

    @Test
    @DisplayName("历史行（net/tax 为 NULL）不被关账检查误报：未拆 ≠ 拆错")
    void legacyRowsDoNotTripCheck() {
        PurchaseOrder order = order("100", "11.30", null, MATERIAL);
        PurchaseReceive receive = receive(order.getId(), "100");
        receiveService.approve(receive.getId());
        jdbc.update("UPDATE purchase_receive_item SET net_amount = NULL, tax_amount = NULL WHERE receive_id = ?",
                receive.getId());
        jdbc.update("UPDATE fin_payable SET net_amount = NULL, tax_amount = NULL WHERE biz_id = ?", receive.getId());

        assertTrue(taxSplitItem().isPassed(), "V108 之前的行按「税 0」兜底，不该算不一致");
    }

    // ------------------------------------------------------------ helpers

    private PeriodCloseCheckItemView taxSplitItem() {
        PeriodCloseCheckView view = checklistService.check(YearMonth.now().toString());
        return view.getItems().stream()
                .filter(i -> PeriodCloseCheck.TAX_SPLIT_INCONSISTENT.equals(i.getCode()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("关账清单没有 TAX_SPLIT_INCONSISTENT，实际="
                        + view.getItems().stream().map(PeriodCloseCheckItemView::getCode).toList()));
    }

    private PurchaseOrder order(String qty, String price, BigDecimal taxRate, Long materialId) {
        PurchaseOrderRequest req = new PurchaseOrderRequest();
        req.setSupplierId(SUPPLIER);
        req.setOrderDate(LocalDate.now());
        PurchaseOrderRequest.Item item = new PurchaseOrderRequest.Item();
        item.setMaterialId(materialId);
        item.setQuantity(new BigDecimal(qty));
        item.setPrice(new BigDecimal(price));
        item.setTaxRate(taxRate);
        req.setItems(List.of(item));
        PurchaseOrder order = orderService.create(req);
        orderService.submit(order.getId());
        orderService.approve(order.getId());
        return order;
    }

    private PurchaseReceive receive(Long orderId, String qty) {
        Long orderItemId = jdbc.queryForObject(
                "SELECT id FROM purchase_order_item WHERE order_id = ? ORDER BY id LIMIT 1", Long.class, orderId);
        ReceiveRequest req = new ReceiveRequest();
        req.setOrderId(orderId);
        req.setWarehouseId(WAREHOUSE);
        req.setReceiveDate(LocalDate.now());
        ReceiveRequest.Item line = new ReceiveRequest.Item();
        line.setOrderItemId(orderItemId);
        line.setQuantity(new BigDecimal(qty));
        req.setItems(List.of(line));
        return receiveService.create(req);
    }

    private PurchaseReturn returnOf(Long receiveId, String qty) {
        Long receiveItemId = jdbc.queryForObject(
                "SELECT id FROM purchase_receive_item WHERE receive_id = ? ORDER BY id LIMIT 1",
                Long.class, receiveId);
        ReturnCreateRequest req = new ReturnCreateRequest();
        req.setSupplierId(SUPPLIER);
        req.setWarehouseId(WAREHOUSE);
        req.setReturnDate(LocalDate.now());
        req.setReturnReason("QUALITY");
        req.setItems(new ArrayList<>());
        ReturnCreateRequest.Item item = new ReturnCreateRequest.Item();
        item.setReceiveItemId(receiveItemId);
        item.setQuantity(new BigDecimal(qty));
        req.getItems().add(item);
        return returnService.create(req);
    }

    private PurchaseOrderItem firstItem(Long orderId) {
        return orderItemMapper.selectList(new LambdaQueryWrapper<PurchaseOrderItem>()
                .eq(PurchaseOrderItem::getOrderId, orderId)
                .orderByAsc(PurchaseOrderItem::getId)).get(0);
    }

    private FinPayable payable(Long receiveId) {
        return payableMapper.selectOne(new LambdaQueryWrapper<FinPayable>()
                .eq(FinPayable::getBizType, "PURCHASE_RECEIVE")
                .eq(FinPayable::getBizId, receiveId)
                .last("LIMIT 1"));
    }

    private long voucherId(String bizType) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id FROM fin_voucher WHERE biz_type = ? AND deleted = FALSE", bizType);
        assertEquals(1, rows.size(), bizType + " 应恰好一张凭证");
        return ((Number) rows.get(0).get("id")).longValue();
    }

    /** 断言分录：key 是科目 code，value 是「带符号净额」（借正贷负） */
    private void assertLines(long voucherId, Map<String, String> expected) {
        List<Map<String, Object>> lines = jdbc.queryForList(
                "SELECT subject_code, debit_amount, credit_amount FROM fin_voucher_line WHERE voucher_id = ?",
                voucherId);
        assertEquals(expected.size(), lines.size(), "分录条数");
        for (Map<String, Object> line : lines) {
            String code = (String) line.get("subject_code");
            BigDecimal signed = ((BigDecimal) line.get("debit_amount"))
                    .subtract((BigDecimal) line.get("credit_amount"));
            String want = expected.get(code);
            assertNotNull(want, "出现意外科目 " + code);
            assertEquals(0, new BigDecimal(want).compareTo(signed), "科目 " + code + " 净额应为 " + want);
        }
    }

    private BigDecimal amount(BalanceSheetView view, String name) {
        return view.getRows().stream()
                .filter(r -> name.equals(r.getName()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("资负表没有「" + name + "」行"))
                .getEndAmount();
    }

    private void setMaterialRate(Long materialId, BigDecimal rate) {
        jdbc.update("UPDATE base_material SET tax_rate = ? WHERE id = ?", rate, materialId);
    }

    private void as(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId, null,
                        List.of(new SimpleGrantedAuthority("purchase:order"))));
    }

    private void seedBaseData() {
        if (supplierMapper.selectById(SUPPLIER) == null) {
            BaseSupplier supplier = new BaseSupplier();
            supplier.setId(SUPPLIER);
            supplier.setCode("PT-TAX-SUP");
            supplier.setName("价税分离测试供应商");
            supplier.setStatus("ENABLED");
            supplier.setDeleted(false);
            supplierMapper.insert(supplier);
        }
        material(MATERIAL, "PT-TAX-MAT", "价税测试物料 13%", RATE_13);
        material(MATERIAL_ZERO, "PT-TAX-MAT0", "价税测试物料 未维护税率", null);
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse warehouse = new BaseWarehouse();
            warehouse.setId(WAREHOUSE);
            warehouse.setCode("PT-TAX-WH");
            warehouse.setName("价税分离测试仓");
            warehouse.setStatus("ENABLED");
            warehouse.setDeleted(false);
            warehouseMapper.insert(warehouse);
        }
    }

    private void material(Long id, String code, String name, BigDecimal rate) {
        BaseMaterial existing = materialMapper.selectById(id);
        if (existing != null) {
            // 同一测试类多例复用物料：税率必须回到本类期望值（跨用例不 clean base_material）
            jdbc.update("UPDATE base_material SET tax_rate = ? WHERE id = ?", rate, id);
            return;
        }
        BaseMaterial material = new BaseMaterial();
        material.setId(id);
        material.setCode(code);
        material.setName(name);
        material.setUnit("PCS");
        material.setStatus("ENABLED");
        material.setDeleted(false);
        material.setTaxRate(rate);
        materialMapper.insert(material);
    }
}
