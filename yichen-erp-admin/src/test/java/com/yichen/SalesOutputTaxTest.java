package com.yichen;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.PeriodCloseCheck;
import com.yichen.common.util.TaxSplit;
import com.yichen.finance.dto.BalanceSheetView;
import com.yichen.finance.dto.PeriodCloseCheckItemView;
import com.yichen.finance.dto.PeriodCloseCheckView;
import com.yichen.finance.entity.FinReceivable;
import com.yichen.finance.mapper.FinReceivableMapper;
import com.yichen.finance.service.BalanceSheetService;
import com.yichen.finance.service.PeriodCloseChecklistService;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.service.InventoryService;
import com.yichen.report.dto.SalesGrossMarginResponse;
import com.yichen.report.service.SalesGrossMarginService;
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

import static org.junit.jupiter.api.Assertions.*;

/**
 * M145 增值税二期：销售销项税与价税分离收口（设计见 {@code docs/vat-output-tax-design.md}）。
 *
 * <p>锁死的口径：
 * <ul>
 *   <li>D4 价内拆分<b>复用 M144 的 {@code TaxSplit}</b>，销售侧不另写公式；</li>
 *   <li>D3 {@code amount} 语义不变（含税合计），应收/账龄/信用/资金计划仍用它——历史链路一行不改；</li>
 *   <li>D5 出库凭证两组五行：收入组「借 1122 含税 / 贷 6001 净额 / 贷 2221-02 税额」+ 成本组两行；零税率时四行；</li>
 *   <li>D6 退货反向：借 6001 净额 / 借 2221-02 税额 / 贷 1122 合计，税率取<b>来源出库行快照</b>；</li>
 *   <li>D7 退货<b>同步回减应收净税</b>（M144 坑 265 的销售侧），{@code net + tax = amount} 恒成立；</li>
 *   <li>D9 M140 毛利收入改读 {@code net_amount}（历史行兜底 {@code amount}），否则毛利高估一个税点；</li>
 *   <li>D10 关账检查 {@code TAX_SPLIT_INCONSISTENT} 在应收与出库行两侧都能红能绿。</li>
 * </ul>
 */
class SalesOutputTaxTest extends PostgresIntegrationTest {

    private static final Long CUSTOMER = 884501L;
    private static final Long MATERIAL = 884502L;       // 税率 13%
    private static final Long MATERIAL_ZERO = 884503L;  // 未维护税率
    private static final Long WAREHOUSE = 884504L;
    private static final BigDecimal RATE_13 = new BigDecimal("0.13");

    @Autowired private SalesOrderService orderService;
    @Autowired private SalesDeliveryService deliveryService;
    @Autowired private SalesReturnService returnService;
    @Autowired private BalanceSheetService balanceSheetService;
    @Autowired private PeriodCloseChecklistService checklistService;
    @Autowired private SalesGrossMarginService marginService;
    @Autowired private InventoryService inventoryService;

    @Autowired private SalesOrderItemMapper orderItemMapper;
    @Autowired private SalesDeliveryItemMapper deliveryItemMapper;
    @Autowired private FinReceivableMapper receivableMapper;
    @Autowired private BaseCustomerMapper customerMapper;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        as(1L);
        jdbc.update("DELETE FROM sales_return_item");
        jdbc.update("DELETE FROM sales_return");
        jdbc.update("DELETE FROM fin_receivable");
        jdbc.update("DELETE FROM fin_arap_adjust");
        jdbc.update("DELETE FROM fin_voucher_line");
        jdbc.update("DELETE FROM fin_voucher");
        jdbc.update("DELETE FROM sales_delivery_item WHERE delivery_id IN "
                + "(SELECT id FROM sales_delivery WHERE customer_id = ?)", CUSTOMER);
        jdbc.update("DELETE FROM sales_delivery WHERE customer_id = ?", CUSTOMER);
        jdbc.update("DELETE FROM sales_order_item WHERE order_id IN "
                + "(SELECT id FROM sales_order WHERE customer_id = ?)", CUSTOMER);
        jdbc.update("DELETE FROM sales_order WHERE customer_id = ?", CUSTOMER);
        seedBaseData();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    // ------------------------------------------------------------ 1 算术

    @Test
    @DisplayName("销售侧复用 TaxSplit：113@13% → 100/13；99.99@13% 尾差也满足净+税=合计；0/null 不产生税额")
    void taxSplitReusedFromCommon() {
        TaxSplit.Split exact = TaxSplit.of(new BigDecimal("113.00"), RATE_13);
        assertEquals(0, new BigDecimal("100.0000").compareTo(exact.net()), "净额 = 113/1.13");
        assertEquals(0, new BigDecimal("13.0000").compareTo(exact.tax()), "税额 = 合计 − 净额");

        BigDecimal odd = new BigDecimal("99.99");
        TaxSplit.Split tail = TaxSplit.of(odd, RATE_13);
        assertEquals(0, odd.compareTo(tail.net().add(tail.tax())), "净额 + 税额必须恒等于合计");
        // 价外公式会得到 13.00，净额 86.99，两者相加 99.99 但「税额 ≠ 合计 − 净额」的语义被破坏（R1 打这条）
        assertEquals(0, odd.subtract(tail.net()).compareTo(tail.tax()), "税额必须定义为合计 − 净额");

        assertFalse(TaxSplit.of(new BigDecimal("100"), BigDecimal.ZERO).hasTax(), "税率 0 无税额行");
        assertFalse(TaxSplit.of(new BigDecimal("100"), null).hasTax(), "未维护税率 = 不征税");
    }

    // ------------------------------------------------------------ 2 订单行快照

    @Test
    @DisplayName("订单行税率快照：物料 13% → 行 0.13 / 净 1000 / 税 130，amount 仍 1130")
    void orderSnapshotsMaterialRate() {
        Fixture f = fixture("100", "11.30", null, MATERIAL);
        SalesOrderItem item = firstItem(f.orderId());
        assertEquals(0, RATE_13.compareTo(item.getTaxRate()), "税率来自物料默认值");
        assertEquals(0, new BigDecimal("1130.0000").compareTo(item.getAmount()), "amount 仍是含税合计");
        assertEquals(0, new BigDecimal("1000.0000").compareTo(item.getNetAmount()), "净额");
        assertEquals(0, new BigDecimal("130.0000").compareTo(item.getTaxAmount()), "税额");
    }

    @Test
    @DisplayName("订单行显式税率优先且校验 0~1：传 0.06 用 6%，传 1.2 报 10001")
    void orderExplicitRateWinsAndRangeChecked() {
        Fixture f = fixture("100", "11.30", new BigDecimal("0.06"), MATERIAL);
        SalesOrderItem item = firstItem(f.orderId());
        assertEquals(0, new BigDecimal("0.06").compareTo(item.getTaxRate()), "显式税率优先于物料");
        assertEquals(0, new BigDecimal("63.9623").compareTo(item.getTaxAmount()), "1130 − 1130/1.06");

        SalesOrderRequest req = new SalesOrderRequest();
        req.setCustomerId(CUSTOMER);
        req.setOrderDate(LocalDate.now());
        SalesOrderRequest.Item line = new SalesOrderRequest.Item();
        line.setMaterialId(MATERIAL);
        line.setQuantity(new BigDecimal("1"));
        line.setPrice(new BigDecimal("10"));
        line.setTaxRate(new BigDecimal("1.2"));
        req.setItems(List.of(line));
        BusinessException ex = assertThrows(BusinessException.class, () -> orderService.create(req));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode(), "税率越界必须是参数错误，不是 500");
        assertTrue(ex.getMessage().contains("0~1"), "提示要写清取值范围，实际=" + ex.getMessage());
    }

    @Test
    @DisplayName("出库行继承订单行税率与拆分：物料后来改 6% 也不影响已下单的行")
    void deliveryInheritsOrderRate() {
        Fixture f = fixture("100", "11.30", null, MATERIAL);
        setMaterialRate(MATERIAL, new BigDecimal("0.06"));

        SalesDeliveryItem line = deliveryItem(f.deliveryId());
        assertEquals(0, RATE_13.compareTo(line.getTaxRate()), "出库行继承订单行快照，不重取物料");
        assertEquals(0, new BigDecimal("1000.0000").compareTo(line.getNetAmount()), "净额");
        assertEquals(0, new BigDecimal("130.0000").compareTo(line.getTaxAmount()), "税额");
        assertEquals(0, RATE_13.compareTo(firstItem(f.orderId()).getTaxRate()), "订单行也不被改");
        setMaterialRate(MATERIAL, RATE_13);
    }

    // ------------------------------------------------------------ 3 凭证

    @Test
    @DisplayName("出库凭证收入组三行：借 1122 1130 / 贷 6001 1000 / 贷 2221-02 130；成本组两行 6401 1000 / 1405 -1000")
    void deliveryVoucherSplitsRevenue() {
        Fixture f = fixture("100", "11.30", null, MATERIAL);
        assertLines(voucherId("SALES_DELIVERY", f.deliveryId()), Map.of(
                "1122", "1130.0000",
                "6001", "-1000.0000",
                "2221-02", "-130.0000",
                "6401", "1000.0000",
                "1405", "-1000.0000"));
    }

    @Test
    @DisplayName("应收仍是含税合计 1130，另存净额 1000 / 税额 130")
    void receivableStaysGrossWithNetTax() {
        Fixture f = fixture("100", "11.30", null, MATERIAL);
        FinReceivable ar = receivable(f.deliveryId());
        assertEquals(0, new BigDecimal("1130.0000").compareTo(ar.getAmount()), "客户欠的是含税总额");
        assertEquals(0, new BigDecimal("1000.0000").compareTo(ar.getNetAmount()), "净额");
        assertEquals(0, new BigDecimal("130.0000").compareTo(ar.getTaxAmount()), "税额");
        assertEquals(0, ar.getAmount().compareTo(ar.getNetAmount().add(ar.getTaxAmount())), "net + tax = amount");
    }

    @Test
    @DisplayName("无税率物料出库：收入组只有两行（不产生 0 金额税额行），凭证共四行")
    void zeroRateMaterialProducesTwoRevenueLines() {
        stock("10");
        Fixture f = fixture("100", "11.30", null, MATERIAL_ZERO);
        Map<String, String> expected = Map.of(
                "1122", "1130.0000",
                "6001", "-1130.0000",
                "6401", "1000.0000",
                "1405", "-1000.0000");
        assertLines(voucherId("SALES_DELIVERY", f.deliveryId()), expected);
    }

    // ------------------------------------------------------------ 4 退货

    @Test
    @DisplayName("退货 30 件红冲：借 6001 300 / 借 2221-02 39 / 贷 1122 339，税率取原出库行快照")
    void returnReversesOutputTaxAtDeliveryRate() {
        Fixture f = fixture("100", "11.30", null, MATERIAL);
        // 改物料税率后先出库一张？顺序无所谓：退货必须认原出库行快照
        setMaterialRate(MATERIAL, new BigDecimal("0.06"));
        SalesReturn ret = returnOf(f, "30");
        returnService.approve(ret.getId());
        assertLines(voucherId("SALES_RETURN", ret.getId()), Map.of(
                "6001", "300.0000",
                "2221-02", "39.0000",
                "1122", "-339.0000",
                "1405", "300.0000",
                "6401", "-300.0000"));
        setMaterialRate(MATERIAL, RATE_13);
    }

    @Test
    @DisplayName("退货同步回减应收净税：1130 → 791 / 700 / 91，net+tax=amount，关账检查通过")
    void returnSyncsReceivableNetAndTax() {
        Fixture f = fixture("100", "11.30", null, MATERIAL);
        SalesReturn ret = returnOf(f, "30");
        returnService.approve(ret.getId());

        FinReceivable ar = receivable(f.deliveryId());
        assertEquals(0, new BigDecimal("791.0000").compareTo(ar.getAmount()), "含税应付冲到 791");
        assertEquals(0, new BigDecimal("700.0000").compareTo(ar.getNetAmount()), "净额同步冲到 700");
        assertEquals(0, new BigDecimal("91.0000").compareTo(ar.getTaxAmount()), "税额同步冲到 91");
        assertEquals(0, ar.getAmount().compareTo(ar.getNetAmount().add(ar.getTaxAmount())),
                "净额 + 税额必须仍等于含税合计（M144 坑 265 的正面断言）");
        PeriodCloseCheckItemView check = checkByCode(checklistService.check(YearMonth.now().toString()));
        assertTrue(check.isPassed(), "正常链路不该报价税分离不一致：" + check.getSummary());
    }

    @Test
    @DisplayName("退货行税率取来源出库行：物料改成 6% 后建退货单，行税率仍是 13%")
    void returnKeepsDeliveryRate() {
        Fixture f = fixture("100", "11.30", null, MATERIAL);
        setMaterialRate(MATERIAL, new BigDecimal("0.06"));
        SalesReturn ret = returnOf(f, "30");
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT tax_rate, net_amount, tax_amount FROM sales_return_item WHERE return_id = ?", ret.getId());
        assertEquals(0, RATE_13.compareTo((BigDecimal) row.get("tax_rate")), "税率快照来自出库行");
        assertEquals(0, new BigDecimal("300.0000").compareTo((BigDecimal) row.get("net_amount")), "净额按本行重拆");
        assertEquals(0, new BigDecimal("39.0000").compareTo((BigDecimal) row.get("tax_amount")), "税额按本行重拆");
        setMaterialRate(MATERIAL, RATE_13);
    }

    // ------------------------------------------------------------ 5 报表与关账

    @Test
    @DisplayName("M145 后毛利收入取净额：出库 1130 含税 → 报表收入 1000，与凭证 6001 一致")
    void grossMarginRevenueIsNet() {
        Fixture f = fixture("100", "11.30", null, MATERIAL);
        SalesGrossMarginResponse resp = marginService.margin(LocalDate.now(), LocalDate.now(), "CUSTOMER", null);
        assertEquals(0, new BigDecimal("1000.0000").compareTo(resp.getTotalRevenue()),
                "毛利收入必须是净额（否则相对净额成本高估一个税点）");
        assertEquals(0, new BigDecimal("0.0000").compareTo(resp.getTotalGrossAmount()),
                "含税 1130 − 净收入 1000 − 净成本 1000 → 毛利 0，而不是 130");

        // 历史行兜底：把出库行 net/tax 置 NULL（模拟 V109 之前）→ 收入回落到含税 amount
        jdbc.update("UPDATE sales_delivery_item SET net_amount = NULL, tax_amount = NULL WHERE delivery_id = ?",
                f.deliveryId());
        SalesGrossMarginResponse legacy = marginService.margin(LocalDate.now(), LocalDate.now(), "CUSTOMER", null);
        assertEquals(0, new BigDecimal("1130.0000").compareTo(legacy.getTotalRevenue()),
                "历史行按「税 0、净额 = 合计」兜底，不能变成 0 或 null");
    }

    @Test
    @DisplayName("关账检查 TAX_SPLIT_INCONSISTENT：正常通过；篡改应收税额后变红并点名")
    void taxSplitCheckTurnsRedOnTamperedRow() {
        Fixture f = fixture("100", "11.30", null, MATERIAL);
        PeriodCloseCheckItemView ok = checkByCode(checklistService.check(YearMonth.now().toString()));
        assertTrue(ok.isPassed(), "正常写入必然一致：" + ok.getSummary());

        jdbc.update("UPDATE fin_receivable SET tax_amount = tax_amount + 1 WHERE biz_type = 'SALES_DELIVERY' "
                + "AND biz_id = ?", f.deliveryId());
        PeriodCloseCheckItemView red = checkByCode(checklistService.check(YearMonth.now().toString()));
        assertFalse(red.isPassed(), "篡改应收税额必须变红");
        assertTrue(red.getSummary().contains("1"), "要点名条数，实际=" + red.getSummary());
    }

    @Test
    @DisplayName("历史行（net/tax 为 NULL）不误报：置 NULL 后关账检查仍通过")
    void legacyRowsDoNotTripCheck() {
        Fixture f = fixture("100", "11.30", null, MATERIAL);
        jdbc.update("UPDATE sales_delivery_item SET net_amount = NULL, tax_amount = NULL WHERE delivery_id = ?",
                f.deliveryId());
        jdbc.update("UPDATE fin_receivable SET net_amount = NULL, tax_amount = NULL WHERE biz_type = 'SALES_DELIVERY' "
                + "AND biz_id = ?", f.deliveryId());
        PeriodCloseCheckItemView check = checkByCode(checklistService.check(YearMonth.now().toString()));
        assertTrue(check.isPassed(), "未拆分的行不是拆错的行：" + check.getSummary());
    }

    @Test
    @DisplayName("历史出库行（net/tax 为 NULL）仍可退货：按「税 0、净额=合计」兜底，凭证不产生 0 金额税额行")
    void legacyDeliveryReturnFallsBackToZeroTax() {
        Fixture f = fixture("100", "11.30", null, MATERIAL);
        // 模拟 V109 之前的出库行（真机 33 张历史已审核出库单三列全 NULL，退货必须还能做）
        jdbc.update("UPDATE sales_delivery_item SET tax_rate = NULL, net_amount = NULL, tax_amount = NULL "
                + "WHERE delivery_id = ?", f.deliveryId());

        SalesReturn ret = returnOf(f, "30");
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT tax_rate, net_amount, tax_amount FROM sales_return_item WHERE return_id = ?", ret.getId());
        assertEquals(0, BigDecimal.ZERO.compareTo((BigDecimal) row.get("tax_amount")), "历史行退货无税额");
        assertEquals(0, new BigDecimal("339.0000").compareTo((BigDecimal) row.get("net_amount")), "净额 = 合计");

        returnService.approve(ret.getId());
        assertLines(voucherId("SALES_RETURN", ret.getId()), Map.of(
                "6001", "339.0000",
                "1122", "-339.0000",
                "1405", "300.0000",
                "6401", "-300.0000"));
        FinReceivable ar = receivable(f.deliveryId());
        assertEquals(0, new BigDecimal("791.0000").compareTo(ar.getAmount()), "含税应付仍按合计冲");
        assertEquals(0, new BigDecimal("130.0000").compareTo(ar.getTaxAmount()),
                "兜底退货的税额是 0，原出库的销项税不该被冲掉");
        assertEquals(0, new BigDecimal("661.0000").compareTo(ar.getNetAmount()), "净额 1000 − 339");
        assertEquals(0, ar.getAmount().compareTo(ar.getNetAmount().add(ar.getTaxAmount())), "net + tax = amount");
    }

    @Test
    @DisplayName("历史草稿出库（M145 前建单、M145 后首次审核）：行上三列为 NULL，审核按税 0 兜底出四行凭证")
    void legacyDraftDeliveryFallsBackToZeroTax() {
        stock("10");
        SalesOrderRequest orderReq = new SalesOrderRequest();
        orderReq.setCustomerId(CUSTOMER);
        orderReq.setOrderDate(LocalDate.now());
        SalesOrderRequest.Item line = new SalesOrderRequest.Item();
        line.setMaterialId(MATERIAL);
        line.setQuantity(new BigDecimal("100"));
        line.setPrice(new BigDecimal("11.30"));
        orderReq.setItems(List.of(line));
        SalesOrder order = orderService.create(orderReq);
        orderService.submit(order.getId());
        orderService.approve(order.getId());
        Long orderItemId = jdbc.queryForObject(
                "SELECT id FROM sales_order_item WHERE order_id = ? ORDER BY id LIMIT 1", Long.class, order.getId());

        DeliveryRequest deliveryReq = new DeliveryRequest();
        deliveryReq.setOrderId(order.getId());
        deliveryReq.setWarehouseId(WAREHOUSE);
        deliveryReq.setDeliveryDate(LocalDate.now());
        DeliveryRequest.Item dLine = new DeliveryRequest.Item();
        dLine.setOrderItemId(orderItemId);
        dLine.setQuantity(new BigDecimal("100"));
        deliveryReq.setItems(List.of(dLine));
        SalesDelivery delivery = deliveryService.create(deliveryReq);

        // 建单在 V109 之前留下的草稿：行上三列都还是 NULL
        jdbc.update("UPDATE sales_delivery_item SET tax_rate = NULL, net_amount = NULL, tax_amount = NULL "
                + "WHERE delivery_id = ?", delivery.getId());
        deliveryService.approve(delivery.getId());

        // 兜底 = 「税 0、净额 = 合计」：收入组只剩 1122/6001 两行，不产生 0 金额税额行（坑 35）
        assertLines(voucherId("SALES_DELIVERY", delivery.getId()), Map.of(
                "1122", "1130.0000",
                "6001", "-1130.0000",
                "6401", "1000.0000",
                "1405", "-1000.0000"));
        FinReceivable ar = receivable(delivery.getId());
        assertEquals(0, new BigDecimal("1130.0000").compareTo(ar.getAmount()), "应收仍是含税合计");
        assertEquals(0, BigDecimal.ZERO.compareTo(ar.getTaxAmount()), "兜底行的税额是 0");
        assertEquals(0, ar.getAmount().compareTo(ar.getNetAmount().add(ar.getTaxAmount())), "net + tax = amount");
    }

    @Test
    @DisplayName("资负表「应交税费」认销项税：出库后显示 +130（贷方余额），表仍平衡")
    void balanceSheetShowsOutputTax() {
        fixture("100", "11.30", null, MATERIAL);
        BalanceSheetView view = balanceSheetService.build(LocalDate.now());
        assertTrue(view.getBalanced(), "diff=" + view.getDiff());
        // 负债行按「贷 − 借」列示：销项税是贷方余额，这里显示 +130（与进项税显示 -130 对称）
        assertEquals(0, new BigDecimal("130").compareTo(amount(view, "应交税费")),
                "2221-02 销项税必须并进「应交税费」行，实际=" + amount(view, "应交税费").toPlainString());
    }

    // ------------------------------------------------------------ 造数与断言 helper

    private record Fixture(Long orderId, Long orderItemId, Long deliveryId, Long deliveryItemId) {
    }

    /** 库存 100 件、成本价 price（出库成本按结存均价 10.00） */
    private void stock(String price) {
        jdbc.update("DELETE FROM inv_stock WHERE material_id IN (?, ?)", MATERIAL, MATERIAL_ZERO);
        jdbc.update("DELETE FROM inv_transaction WHERE material_id IN (?, ?)", MATERIAL, MATERIAL_ZERO);
        inventoryService.increase(MATERIAL, WAREHOUSE, new BigDecimal("100"), new BigDecimal(price),
                "PUR_IN", "M145-TEST", 1L, "M145-INIT");
        inventoryService.increase(MATERIAL_ZERO, WAREHOUSE, new BigDecimal("100"), new BigDecimal(price),
                "PUR_IN", "M145-TEST", 2L, "M145-INIT-Z");
    }

    private Fixture fixture(String qty, String price, BigDecimal taxRate, Long materialId) {
        stock("10");
        SalesOrderRequest orderReq = new SalesOrderRequest();
        orderReq.setCustomerId(CUSTOMER);
        orderReq.setOrderDate(LocalDate.now());
        SalesOrderRequest.Item line = new SalesOrderRequest.Item();
        line.setMaterialId(materialId);
        line.setQuantity(new BigDecimal(qty));
        line.setPrice(new BigDecimal(price));
        line.setTaxRate(taxRate);
        orderReq.setItems(List.of(line));
        SalesOrder order = orderService.create(orderReq);
        orderService.submit(order.getId());
        orderService.approve(order.getId());

        Long orderItemId = jdbc.queryForObject(
                "SELECT id FROM sales_order_item WHERE order_id = ? ORDER BY id LIMIT 1", Long.class, order.getId());

        DeliveryRequest deliveryReq = new DeliveryRequest();
        deliveryReq.setOrderId(order.getId());
        deliveryReq.setWarehouseId(WAREHOUSE);
        deliveryReq.setDeliveryDate(LocalDate.now());
        DeliveryRequest.Item dLine = new DeliveryRequest.Item();
        dLine.setOrderItemId(orderItemId);
        dLine.setQuantity(new BigDecimal(qty));
        deliveryReq.setItems(List.of(dLine));
        SalesDelivery delivery = deliveryService.create(deliveryReq);
        deliveryService.approve(delivery.getId());

        Long deliveryItemId = jdbc.queryForObject(
                "SELECT id FROM sales_delivery_item WHERE delivery_id = ? ORDER BY id LIMIT 1",
                Long.class, delivery.getId());
        return new Fixture(order.getId(), orderItemId, delivery.getId(), deliveryItemId);
    }

    private SalesReturn returnOf(Fixture f, String qty) {
        SalesReturnCreateRequest req = new SalesReturnCreateRequest();
        req.setDeliveryId(f.deliveryId());
        req.setReturnDate(LocalDate.now());
        req.setReturnReason("QUALITY");
        req.setItems(new ArrayList<>());
        SalesReturnCreateRequest.Item item = new SalesReturnCreateRequest.Item();
        item.setDeliveryItemId(f.deliveryItemId());
        item.setQuantity(new BigDecimal(qty));
        req.getItems().add(item);
        return returnService.create(req);
    }

    private SalesOrderItem firstItem(Long orderId) {
        return orderItemMapper.selectList(new LambdaQueryWrapper<SalesOrderItem>()
                .eq(SalesOrderItem::getOrderId, orderId)
                .orderByAsc(SalesOrderItem::getId)).get(0);
    }

    private SalesDeliveryItem deliveryItem(Long deliveryId) {
        return deliveryItemMapper.selectList(new LambdaQueryWrapper<SalesDeliveryItem>()
                .eq(SalesDeliveryItem::getDeliveryId, deliveryId)
                .orderByAsc(SalesDeliveryItem::getId)).get(0);
    }

    private FinReceivable receivable(Long deliveryId) {
        return receivableMapper.selectOne(new LambdaQueryWrapper<FinReceivable>()
                .eq(FinReceivable::getBizType, "SALES_DELIVERY")
                .eq(FinReceivable::getBizId, deliveryId)
                .last("LIMIT 1"));
    }

    private long voucherId(String bizType, Long bizId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id FROM fin_voucher WHERE biz_type = ? AND biz_id = ? AND deleted = FALSE", bizType, bizId);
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

    private PeriodCloseCheckItemView checkByCode(PeriodCloseCheckView view) {
        return view.getItems().stream()
                .filter(i -> PeriodCloseCheck.TAX_SPLIT_INCONSISTENT.equals(i.getCode()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("关账清单没有 TAX_SPLIT_INCONSISTENT，实际="
                        + view.getItems().stream().map(PeriodCloseCheckItemView::getCode).toList()));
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
                        List.of(new SimpleGrantedAuthority("sales:order"))));
    }

    private void seedBaseData() {
        if (customerMapper.selectById(CUSTOMER) == null) {
            BaseCustomer customer = new BaseCustomer();
            customer.setId(CUSTOMER);
            customer.setCode("OT-TAX-CUS");
            customer.setName("销项税测试客户");
            customer.setStatus("ENABLED");
            customer.setDeleted(false);
            customerMapper.insert(customer);
        }
        material(MATERIAL, "OT-TAX-MAT", "销项税测试物料 13%", RATE_13);
        material(MATERIAL_ZERO, "OT-TAX-MAT0", "销项税测试物料 未维护税率", null);
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse warehouse = new BaseWarehouse();
            warehouse.setId(WAREHOUSE);
            warehouse.setCode("OT-TAX-WH");
            warehouse.setName("销项税测试仓");
            warehouse.setStatus("ENABLED");
            warehouse.setDeleted(false);
            warehouseMapper.insert(warehouse);
        }
    }

    private void material(Long id, String code, String name, BigDecimal rate) {
        BaseMaterial existing = materialMapper.selectById(id);
        if (existing != null) {
            // 同一测试类多例复用物料：税率必须回到本类期望值（跨用例不清 base_material）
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
