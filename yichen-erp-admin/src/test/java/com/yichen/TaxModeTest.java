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
import com.yichen.common.util.TaxMode;
import com.yichen.common.util.TaxSplit;
import com.yichen.finance.entity.FinPayable;
import com.yichen.finance.entity.FinReceivable;
import com.yichen.finance.mapper.FinPayableMapper;
import com.yichen.finance.mapper.FinReceivableMapper;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.service.InventoryService;
import com.yichen.purchase.dto.PurchaseOrderRequest;
import com.yichen.purchase.dto.ReceiveRequest;
import com.yichen.purchase.dto.ReturnCreateRequest;
import com.yichen.purchase.entity.PurchaseOrder;
import com.yichen.purchase.entity.PurchaseOrderItem;
import com.yichen.purchase.entity.PurchaseReceive;
import com.yichen.purchase.entity.PurchaseReceiveItem;
import com.yichen.purchase.mapper.PurchaseOrderItemMapper;
import com.yichen.purchase.entity.PurchaseReturn;
import com.yichen.purchase.mapper.PurchaseReceiveItemMapper;
import com.yichen.purchase.service.PurchaseOrderService;
import com.yichen.purchase.service.PurchaseReceiveService;
import com.yichen.purchase.service.PurchaseReturnService;
import com.yichen.sales.dto.DeliveryRequest;
import com.yichen.sales.dto.PriceQuoteView;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M146 价税模式：单据级「含税 / 不含税」录入口径（设计见 {@code docs/tax-mode-design.md}）。
 *
 * <p>锁死的口径：
 * <ul>
 *   <li>D1 {@code amount} 在任何口径下都是<b>价税合计</b>，{@code net + tax == amount} 恒成立；</li>
 *   <li>D3/D4 价外：{@code net = qty × price}（精确、不带除法）、{@code tax = round(net × r, 4)}、
 *       {@code amount = net + tax}；价内仍走原 {@code TaxSplit.of}，行为逐位不变；</li>
 *   <li>判据 1 <b>两种录入等价</b>：100 × 10.00（价外）与 100 × 11.30（价内）@13% 得到同一组数字；</li>
 *   <li>D2/D7 口径落库并<b>向下继承</b>：出库/入库行继承订单行、退货行继承来源行，不按当前单据头重取；</li>
 *   <li>D6 历史单 {@code tax_mode} 落库即 {@code INCLUSIVE}，读取侧不需要兜底分支；</li>
 *   <li>D10 非法口径报参数错误，不静默按含税处理。</li>
 * </ul>
 */
class TaxModeTest extends PostgresIntegrationTest {

    private static final Long CUSTOMER = 884601L;
    private static final Long SUPPLIER = 884602L;
    private static final Long MATERIAL = 884603L;   // 税率 13%
    private static final Long MATERIAL_ZERO = 884604L;
    private static final Long WH = 884605L;
    private static final BigDecimal RATE_13 = new BigDecimal("0.13");

    @Autowired private SalesOrderService orderService;
    @Autowired private SalesDeliveryService deliveryService;
    @Autowired private SalesReturnService returnService;
    @Autowired private PurchaseOrderService purOrderService;
    @Autowired private PurchaseReceiveService receiveService;
    @Autowired private PurchaseReturnService purReturnService;
    @Autowired private InventoryService inventoryService;

    @Autowired private SalesOrderItemMapper orderItemMapper;
    @Autowired private SalesDeliveryItemMapper deliveryItemMapper;
    @Autowired private PurchaseOrderItemMapper purOrderItemMapper;
    @Autowired private PurchaseReceiveItemMapper receiveItemMapper;
    @Autowired private FinReceivableMapper receivableMapper;
    @Autowired private FinPayableMapper payableMapper;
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
        jdbc.update("DELETE FROM inv_stock WHERE material_id IN (?, ?)", MATERIAL, MATERIAL_ZERO);
        jdbc.update("DELETE FROM inv_transaction WHERE material_id IN (?, ?)", MATERIAL, MATERIAL_ZERO);
        seedBaseData();
        // base_material 跨用例不清：参考价必须回到 NULL，否则「自动取价」用例之间互相污染
        jdbc.update("UPDATE base_material SET sale_price = NULL, purchase_price = NULL WHERE id = ?", MATERIAL);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    // ------------------------------------------------------------ 1 算术

    @Test
    @DisplayName("价外拆分：net 原样、tax = round(net × r)，两者相加即合计（无除法、无尾差）")
    void exclusiveSplitMath() {
        TaxSplit.Split s = TaxSplit.ofExclusive(new BigDecimal("1000"), RATE_13);
        assertEquals(0, new BigDecimal("1000.0000").compareTo(s.net()), "净额原样返回");
        assertEquals(0, new BigDecimal("130.0000").compareTo(s.tax()), "税额 130");

        TaxSplit.Split odd = TaxSplit.ofExclusive(new BigDecimal("99.99"), RATE_13);
        assertEquals(0, new BigDecimal("99.9900").compareTo(odd.net()));
        assertEquals(0, new BigDecimal("12.9987").compareTo(odd.tax()), "99.99 × 13% = 12.9987");

        TaxSplit.Split zero = TaxSplit.ofExclusive(new BigDecimal("500"), BigDecimal.ZERO);
        assertEquals(0, BigDecimal.ZERO.setScale(4).compareTo(zero.tax()), "零税率税额为 0");

        assertThrows(IllegalArgumentException.class,
                () -> TaxSplit.ofExclusive(new BigDecimal("100"), new BigDecimal("1.5")),
                "税率超 1 应报错");
    }

    @Test
    @DisplayName("判据 1：100 × 10.00（价外）与 100 × 11.30（价内）@13% 得到同一组净额/税额/合计")
    void exclusiveAndInclusiveAreEquivalent() {
        SalesOrderItem inc = firstItem(createSalesOrder("100", "11.30", TaxMode.INCLUSIVE));
        SalesOrderItem exc = firstItem(createSalesOrder("100", "10.00", TaxMode.EXCLUSIVE));

        assertParts(inc, "1130.0000", "1000.0000", "130.0000", "价内");
        assertParts(exc, "1130.0000", "1000.0000", "130.0000", "价外");
        assertEquals(TaxMode.INCLUSIVE, inc.getTaxMode());
        assertEquals(TaxMode.EXCLUSIVE, exc.getTaxMode());
        assertEquals(0, inc.getAmount().compareTo(exc.getAmount()), "两种录入金额必须一致");
    }

    @Test
    @DisplayName("价外行的净额与 qty × price 精确相等（价内是倒算，此处不得有除法痕迹）")
    void exclusiveNetEqualsQtyTimesPrice() {
        SalesOrderItem item = firstItem(createSalesOrder("33", "7.77", TaxMode.EXCLUSIVE));
        assertEquals(0, new BigDecimal("256.4100").compareTo(item.getNetAmount()),
                "33 × 7.77 = 256.41 必须精确");
        assertEquals(0, new BigDecimal("33.3333").compareTo(item.getTaxAmount()), "256.41 × 13% = 33.3333");
        assertEquals(0, new BigDecimal("289.7433").compareTo(item.getAmount()), "合计 = 净额 + 税额");
    }

    @Test
    @DisplayName("非法口径报参数错误，不静默按含税处理（D10）")
    void invalidModeRejected() {
        SalesOrderRequest req = baseSalesReq("100", "10.00");
        req.setTaxMode("FOO");
        BusinessException ex = assertThrows(BusinessException.class, () -> orderService.create(req));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("INCLUSIVE") && ex.getMessage().contains("EXCLUSIVE"),
                "提示要含两种合法值，实际=" + ex.getMessage());
    }

    @Test
    @DisplayName("改单不传口径时保留原口径（不能改回含税，坑 16 的反面）")
    void updateKeepsModeWhenOmitted() {
        Long orderId = createSalesOrder("100", "10.00", TaxMode.EXCLUSIVE);
        SalesOrderRequest req = baseSalesReq("100", "10.00");
        req.setTaxMode(null);
        orderService.update(orderId, req);
        assertEquals(TaxMode.EXCLUSIVE, orderService.detail(orderId).getOrder().getTaxMode(),
                "留空应保留价外，而不是回落到含税");
        assertEquals(TaxMode.EXCLUSIVE, firstItem(orderId).getTaxMode(), "行快照同步保留");
    }

    // ------------------------------------------------------------ 2 销售链路

    @Test
    @DisplayName("价外订单出库：行继承口径，凭证收入组三行 + 成本组两行，应收仍含税")
    void exclusiveDeliveryVoucherAndReceivable() {
        SalesOrderItem orderItem = firstItem(createSalesOrder("100", "10.00", TaxMode.EXCLUSIVE));
        SalesDelivery delivery = deliver(orderItem, "100");
        SalesDeliveryItem item = deliveryItem(delivery.getId());

        assertParts(item, "1130.0000", "1000.0000", "130.0000", "出库行");
        assertEquals(TaxMode.EXCLUSIVE, item.getTaxMode(), "出库行必须继承价外口径");

        assertLines(voucherId("SALES_DELIVERY", delivery.getId()), Map.of(
                "1122", "1130.0000",
                "6001", "-1000.0000",
                "2221-02", "-130.0000",
                "6401", "1000.0000",
                "1405", "-1000.0000"));

        FinReceivable ar = receivable(delivery.getId());
        assertParts(ar.getAmount(), ar.getNetAmount(), ar.getTaxAmount(), "应收");
    }

    @Test
    @DisplayName("价外分两次出库：税额不漂移（各 65，合计 130，与整单一致）")
    void partialDeliveryKeepsTaxExact() {
        SalesOrderItem orderItem = firstItem(createSalesOrder("100", "10.00", TaxMode.EXCLUSIVE));
        SalesDelivery first = deliver(orderItem, "50");
        SalesDelivery second = deliver(orderItem, "50");

        assertParts(deliveryItem(first.getId()), "565.0000", "500.0000", "65.0000", "第一批");
        assertParts(deliveryItem(second.getId()), "565.0000", "500.0000", "65.0000", "第二批");
        assertEquals(0, new BigDecimal("130.0000").compareTo(
                        deliveryItem(first.getId()).getTaxAmount().add(deliveryItem(second.getId()).getTaxAmount())),
                "两批税额合计应等于整单税额");
    }

    @Test
    @DisplayName("价外出库退货：退货行继承来源口径，红冲三行，税率取来源行")
    void returnInheritsExclusiveMode() {
        SalesOrderItem orderItem = firstItem(createSalesOrder("100", "10.00", TaxMode.EXCLUSIVE));
        SalesDelivery delivery = deliver(orderItem, "100");
        Long deliveryItemId = deliveryItem(delivery.getId()).getId();

        com.yichen.sales.dto.SalesReturnCreateRequest req = new SalesReturnCreateRequest();
        req.setDeliveryId(delivery.getId());
        req.setReturnDate(LocalDate.now());
        req.setReturnReason("QUALITY");
        req.setItems(new ArrayList<>());
        SalesReturnCreateRequest.Item line = new SalesReturnCreateRequest.Item();
        line.setDeliveryItemId(deliveryItemId);
        line.setQuantity(new BigDecimal("30"));
        req.getItems().add(line);
        SalesReturn ret = returnService.create(req);

        BigDecimal retAmount = new BigDecimal(jdbc.queryForObject(
                "SELECT amount FROM sales_return_item WHERE return_id = ? ORDER BY id LIMIT 1",
                BigDecimal.class, ret.getId()).toString());
        BigDecimal retNet = new BigDecimal(jdbc.queryForObject(
                "SELECT net_amount FROM sales_return_item WHERE return_id = ? ORDER BY id LIMIT 1",
                BigDecimal.class, ret.getId()).toString());
        BigDecimal retTax = new BigDecimal(jdbc.queryForObject(
                "SELECT tax_amount FROM sales_return_item WHERE return_id = ? ORDER BY id LIMIT 1",
                BigDecimal.class, ret.getId()).toString());
        String retMode = jdbc.queryForObject(
                "SELECT tax_mode FROM sales_return_item WHERE return_id = ? ORDER BY id LIMIT 1",
                String.class, ret.getId());
        assertParts(retAmount, retNet, retTax, "退货行");
        assertEquals(TaxMode.EXCLUSIVE, retMode, "退货行必须继承来源出库行口径");

        returnService.approve(ret.getId());
        assertLines(voucherId("SALES_RETURN", ret.getId()), Map.of(
                "1405", "300.0000",
                "6401", "-300.0000",
                "6001", "300.0000",
                "2221-02", "39.0000",
                "1122", "-339.0000"));
    }

    @Test
    @DisplayName("价外 + 零税率物料：收入组只两行（坑 35 的 signum()>0 判断）")
    void exclusiveZeroRateTwoRevenueLines() {
        SalesOrderRequest req = baseSalesReq("100", "10.00");
        req.setTaxMode(TaxMode.EXCLUSIVE);
        req.getItems().get(0).setMaterialId(MATERIAL_ZERO);
        SalesOrder order = orderService.create(req);
        orderService.submit(order.getId());
        orderService.approve(order.getId());
        SalesOrderItem orderItem = firstItem(order.getId());
        assertEquals(0, BigDecimal.ZERO.setScale(4).compareTo(orderItem.getTaxAmount()));

        SalesDelivery delivery = deliver(orderItem, "100");
        assertLines(voucherId("SALES_DELIVERY", delivery.getId()), Map.of(
                "1122", "1000.0000",
                "6001", "-1000.0000",
                "6401", "1000.0000",
                "1405", "-1000.0000"));
    }

    // ------------------------------------------------------------ 3 采购链路

    @Test
    @DisplayName("价外采购：订单行/入库行同口径，入库凭证三行，库存按净单价 10.00 入账")
    void purchaseExclusiveVoucherAndStockCost() {
        PurchaseOrder order = createPurOrder("100", "10.00", TaxMode.EXCLUSIVE);
        PurchaseOrderItem orderItem = purOrderItem(order.getId());
        assertParts(orderItem.getAmount(), orderItem.getNetAmount(), orderItem.getTaxAmount(), "采购订单行");
        assertEquals(TaxMode.EXCLUSIVE, orderItem.getTaxMode());

        PurchaseReceive receive = receive(order, orderItem, "100");
        PurchaseReceiveItem item = receiveItem(receive.getId());
        assertParts(item.getAmount(), item.getNetAmount(), item.getTaxAmount(), "入库行");
        assertEquals(TaxMode.EXCLUSIVE, item.getTaxMode());

        assertLines(voucherId("PURCHASE_RECEIVE", receive.getId()), Map.of(
                "1405", "1000.0000",
                "2221-01", "130.0000",
                "2202", "-1130.0000"));

        FinPayable ap = payable(receive.getId());
        assertParts(ap.getAmount(), ap.getNetAmount(), ap.getTaxAmount(), "应付");

        BigDecimal cost = new BigDecimal(jdbc.queryForObject(
                "SELECT cost_price FROM inv_stock WHERE material_id = ?", BigDecimal.class, MATERIAL).toString());
        assertEquals(0, new BigDecimal("10.0000").compareTo(cost), "价外入库成本必须是净单价 10.00");
        // 收完就退，避免污染同类的后续用例（inv_stock 在 setUp 里也会清，但顺序不可依赖）
        assertEquals(0, new BigDecimal("100.0000").compareTo(item.getQuantity()));
    }

    @Test
    @DisplayName("价外采购退货：退货行继承来源入库行口径，进项税按来源税率冲回")
    void purchaseReturnInheritsExclusiveMode() {
        PurchaseOrder order = createPurOrder("100", "10.00", TaxMode.EXCLUSIVE);
        PurchaseOrderItem orderItem = purOrderItem(order.getId());
        PurchaseReceive receive = receive(order, orderItem, "100");
        PurchaseReceiveItem receiveItem = receiveItem(receive.getId());

        ReturnCreateRequest req = new ReturnCreateRequest();
        req.setSupplierId(SUPPLIER);
        req.setWarehouseId(WH);
        req.setReturnDate(LocalDate.now());
        req.setReturnReason("QUALITY");
        req.setItems(new ArrayList<>());
        ReturnCreateRequest.Item line = new ReturnCreateRequest.Item();
        line.setReceiveItemId(receiveItem.getId());
        line.setQuantity(new BigDecimal("30"));
        req.getItems().add(line);
        PurchaseReturn ret = purReturnService.create(req);
        purReturnService.approve(ret.getId());

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT amount, net_amount, tax_amount, tax_mode FROM purchase_return_item"
                        + " WHERE return_id = ? ORDER BY id LIMIT 1", ret.getId());
        assertParts((BigDecimal) row.get("amount"), (BigDecimal) row.get("net_amount"),
                (BigDecimal) row.get("tax_amount"), "采购退货行");
        assertEquals(TaxMode.EXCLUSIVE, row.get("tax_mode"), "退货行必须继承来源入库行口径");

        assertLines(voucherId("PURCHASE_RETURN", ret.getId()), Map.of(
                "2202", "339.0000",
                "1405", "-300.0000",
                "2221-01", "-39.0000"));
    }

    // ------------------------------------------------------------ 4 历史兼容

    @Test
    @DisplayName("历史单（口径走默认 INCLUSIVE、税率/净额/税额全 NULL）：出库按无税兜底，全额进收入")
    void legacyOrderFallsBackToInclusive() {
        long orderId = 884699L;
        long orderItemId = 884698L;
        jdbc.update("INSERT INTO sales_order (id, tenant_id, doc_no, customer_id, order_date, status,"
                        + " total_amount, version, deleted, created_time, updated_time)"
                        + " VALUES (?, 1, 'SO-M146-LEGACY', ?, CURRENT_DATE, 'APPROVED', 1130, 1, FALSE,"
                        + " CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", orderId, CUSTOMER);
        jdbc.update("INSERT INTO sales_order_item (id, tenant_id, order_id, material_id, quantity, price,"
                        + " amount, status, row_status, delivered_qty, delivery_date, version, deleted,"
                        + " created_time, updated_time)"
                        + " VALUES (?, 1, ?, ?, 100, 11.30, 1130, 'NORMAL', 'NORMAL', 0, CURRENT_DATE, 1, FALSE,"
                        + " CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", orderItemId, orderId, MATERIAL);
        jdbc.update("UPDATE inv_stock SET quantity = 100");

        SalesOrderItem legacy = orderItemMapper.selectById(orderItemId);
        assertEquals(TaxMode.INCLUSIVE, legacy.getTaxMode(), "迁移默认值必须让历史单落到价内");
        assertNull(legacy.getTaxRate(), "历史行税率仍为 NULL");
        assertNull(legacy.getNetAmount());

        SalesDelivery delivery = deliver(legacy, "100");
        SalesDeliveryItem item = deliveryItem(delivery.getId());
        // 历史行 tax_rate 为 NULL：价内拆分拿不到税率即按「无税」兜底，全额进收入（与 M145 前口径一致），
        // 不去物料表现取税率——那样历史单据的金额会随物料税率调整而漂移
        assertParts(item, "1130.0000", "1130.0000", "0.0000", "历史单出库行");
        assertEquals(TaxMode.INCLUSIVE, item.getTaxMode());
        assertLines(voucherId("SALES_DELIVERY", delivery.getId()), Map.of(
                "1122", "1130.0000",
                "6001", "-1130.0000",
                "6401", "1000.0000",
                "1405", "-1000.0000"));
    }

    // ------------------------------------------------------------ 5 自动取价折算（D8）

    @Test
    @DisplayName("价外自动取价：物料参考价 11.30 是含税价，落行单价折成 10.0000")
    void exclusiveAutoPriceConvertsGrossToNet() {
        jdbc.update("UPDATE base_material SET sale_price = 11.30 WHERE id = ?", MATERIAL);
        SalesOrderItem item = firstItem(createAutoOrder(TaxMode.EXCLUSIVE));

        assertParts(item, "1130.0000", "1000.0000", "130.0000", "价外自动取价行");
        assertEquals(0, new BigDecimal("10.0000").compareTo(item.getPrice()),
                "单价必须折成净价，不能把含税 11.30 当净价用（否则金额虚高 13%）");
        assertEquals(PriceQuoteView.MATERIAL, item.getPriceSource(), "来源仍是物料参考价");
    }

    @Test
    @DisplayName("价外手工价不折算：业务员敲 10.00 就是净价 10.00，金额 1130")
    void exclusiveManualPriceNotConverted() {
        jdbc.update("UPDATE base_material SET sale_price = 11.30 WHERE id = ?", MATERIAL);
        SalesOrderItem item = firstItem(createSalesOrder("100", "10.00", TaxMode.EXCLUSIVE));

        assertEquals(0, new BigDecimal("10.0000").compareTo(item.getPrice()), "手工价原样落库");
        assertEquals(0, new BigDecimal("1130.0000").compareTo(item.getAmount()), "金额 1000 + 130");
        assertEquals(PriceQuoteView.MANUAL, item.getPriceSource());
    }

    @Test
    @DisplayName("价内自动取价不折算：参考价 11.30 原样落库，金额 1130（M145 口径不许变）")
    void inclusiveAutoPriceStaysGross() {
        jdbc.update("UPDATE base_material SET sale_price = 11.30 WHERE id = ?", MATERIAL);
        SalesOrderItem item = firstItem(createAutoOrder(TaxMode.INCLUSIVE));

        assertEquals(0, new BigDecimal("11.3000").compareTo(item.getPrice()), "价内价就是含税价，不折算");
        assertParts(item, "1130.0000", "1000.0000", "130.0000", "价内自动取价行");
    }

    @Test
    @DisplayName("价外采购自动取价：物料参考进价 11.30 折成净价 10.0000，入库成本按净单价")
    void purchaseExclusiveAutoPriceConvertsGrossToNet() {
        jdbc.update("UPDATE base_material SET purchase_price = 11.30 WHERE id = ?", MATERIAL);
        PurchaseOrderRequest req = new PurchaseOrderRequest();
        req.setSupplierId(SUPPLIER);
        req.setOrderDate(LocalDate.now());
        req.setTaxMode(TaxMode.EXCLUSIVE);
        PurchaseOrderRequest.Item line = new PurchaseOrderRequest.Item();
        line.setMaterialId(MATERIAL);
        line.setQuantity(new BigDecimal("100"));
        line.setTaxRate(RATE_13);
        req.setItems(List.of(line));
        Long orderId = purOrderService.create(req).getId();
        PurchaseOrderItem item = purOrderItem(orderId);

        assertEquals(0, new BigDecimal("10.0000").compareTo(item.getPrice()), "参考进价是含税价，必须折成净价");
        assertParts(item.getAmount(), item.getNetAmount(), item.getTaxAmount(), "价外采购自动取价行");
        assertEquals(TaxMode.EXCLUSIVE, item.getTaxMode());
    }

    private Long createAutoOrder(String mode) {
        SalesOrderRequest req = new SalesOrderRequest();
        req.setCustomerId(CUSTOMER);
        req.setOrderDate(LocalDate.now());
        req.setTaxMode(mode);
        SalesOrderRequest.Item line = new SalesOrderRequest.Item();
        line.setMaterialId(MATERIAL);
        line.setQuantity(new BigDecimal("100"));
        req.setItems(new ArrayList<>(List.of(line)));
        return orderService.create(req).getId();
    }

    // ------------------------------------------------------------ helpers

    private void assertParts(Object amount, Object net, Object tax, String who) {
        assertParts(new BigDecimal(amount.toString()), new BigDecimal(net.toString()),
                new BigDecimal(tax.toString()), who);
    }

    private void assertParts(BigDecimal amount, BigDecimal net, BigDecimal tax, String who) {
        assertEquals(0, amount.compareTo(net.add(tax)), who + "：net + tax 必须等于价税合计");
    }

    private void assertParts(SalesOrderItem item, String amount, String net, String tax, String who) {
        assertParts(item.getAmount(), item.getNetAmount(), item.getTaxAmount(), who);
        assertEquals(0, new BigDecimal(amount).compareTo(item.getAmount()), who + " 合计");
        assertEquals(0, new BigDecimal(net).compareTo(item.getNetAmount()), who + " 净额");
        assertEquals(0, new BigDecimal(tax).compareTo(item.getTaxAmount()), who + " 税额");
    }

    private void assertParts(SalesDeliveryItem item, String amount, String net, String tax, String who) {
        assertParts(item.getAmount(), item.getNetAmount(), item.getTaxAmount(), who);
        assertEquals(0, new BigDecimal(amount).compareTo(item.getAmount()), who + " 合计");
        assertEquals(0, new BigDecimal(net).compareTo(item.getNetAmount()), who + " 净额");
        assertEquals(0, new BigDecimal(tax).compareTo(item.getTaxAmount()), who + " 税额");
    }

    private SalesOrderRequest baseSalesReq(String qty, String price) {
        SalesOrderRequest req = new SalesOrderRequest();
        req.setCustomerId(CUSTOMER);
        req.setOrderDate(LocalDate.now());
        SalesOrderRequest.Item line = new SalesOrderRequest.Item();
        line.setMaterialId(MATERIAL);
        line.setQuantity(new BigDecimal(qty));
        line.setPrice(new BigDecimal(price));
        req.setItems(new ArrayList<>(List.of(line)));
        return req;
    }

    private Long createSalesOrder(String qty, String price, String mode) {
        SalesOrderRequest req = baseSalesReq(qty, price);
        req.setTaxMode(mode);
        return orderService.create(req).getId();
    }

    private SalesDelivery deliver(SalesOrderItem orderItem, String qty) {
        // 已审批的销售订单：helper 返回的是草稿单 id 的场景由调用方自行 submit/approve
        SalesOrder order = orderService.detail(orderItem.getOrderId()).getOrder();
        if ("DRAFT".equals(order.getStatus())) {
            orderService.submit(order.getId());
            orderService.approve(order.getId());
        }
        DeliveryRequest req = new DeliveryRequest();
        req.setOrderId(order.getId());
        req.setWarehouseId(WH);
        req.setDeliveryDate(LocalDate.now());
        DeliveryRequest.Item line = new DeliveryRequest.Item();
        line.setOrderItemId(orderItem.getId());
        line.setQuantity(new BigDecimal(qty));
        req.setItems(List.of(line));
        SalesDelivery delivery = deliveryService.create(req);
        deliveryService.approve(delivery.getId());
        return delivery;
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

    private FinPayable payable(Long receiveId) {
        return payableMapper.selectOne(new LambdaQueryWrapper<FinPayable>()
                .eq(FinPayable::getBizType, "PURCHASE_RECEIVE")
                .eq(FinPayable::getBizId, receiveId)
                .last("LIMIT 1"));
    }

    private PurchaseOrder createPurOrder(String qty, String price, String mode) {
        PurchaseOrderRequest req = new PurchaseOrderRequest();
        req.setSupplierId(SUPPLIER);
        req.setOrderDate(LocalDate.now());
        req.setTaxMode(mode);
        PurchaseOrderRequest.Item line = new PurchaseOrderRequest.Item();
        line.setMaterialId(MATERIAL);
        line.setQuantity(new BigDecimal(qty));
        line.setPrice(new BigDecimal(price));
        line.setTaxRate(RATE_13);
        req.setItems(List.of(line));
        PurchaseOrder order = purOrderService.create(req);
        purOrderService.submit(order.getId());
        purOrderService.approve(order.getId());
        return purOrderService.detail(order.getId()).getOrder();
    }

    private PurchaseOrderItem purOrderItem(Long orderId) {
        return purOrderItemMapper.selectList(new LambdaQueryWrapper<PurchaseOrderItem>()
                .eq(PurchaseOrderItem::getOrderId, orderId)
                .orderByAsc(PurchaseOrderItem::getId)).get(0);
    }

    private PurchaseReceive receive(PurchaseOrder order, PurchaseOrderItem orderItem, String qty) {
        ReceiveRequest req = new ReceiveRequest();
        req.setOrderId(order.getId());
        req.setWarehouseId(WH);
        req.setReceiveDate(LocalDate.now());
        ReceiveRequest.Item line = new ReceiveRequest.Item();
        line.setOrderItemId(orderItem.getId());
        line.setQuantity(new BigDecimal(qty));
        req.setItems(List.of(line));
        PurchaseReceive receive = receiveService.create(req);
        receiveService.approve(receive.getId());
        return receive;
    }

    private PurchaseReceiveItem receiveItem(Long receiveId) {
        return receiveItemMapper.selectList(new LambdaQueryWrapper<PurchaseReceiveItem>()
                .eq(PurchaseReceiveItem::getReceiveId, receiveId)
                .orderByAsc(PurchaseReceiveItem::getId)).get(0);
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

    private void as(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId, null,
                        List.of(new SimpleGrantedAuthority("sales:order"),
                                new SimpleGrantedAuthority("purchase:order"))));
    }

    private void seedBaseData() {
        if (customerMapper.selectById(CUSTOMER) == null) {
            BaseCustomer customer = new BaseCustomer();
            customer.setId(CUSTOMER);
            customer.setCode("TM-CUS");
            customer.setName("价税模式测试客户");
            customer.setStatus("ENABLED");
            customer.setDeleted(false);
            customerMapper.insert(customer);
        }
        if (supplierMapper.selectById(SUPPLIER) == null) {
            BaseSupplier supplier = new BaseSupplier();
            supplier.setId(SUPPLIER);
            supplier.setCode("TM-SUP");
            supplier.setName("价税模式测试供应商");
            supplier.setStatus("ENABLED");
            supplier.setDeleted(false);
            supplierMapper.insert(supplier);
        }
        material(MATERIAL, "TM-MAT", "价税模式测试物料 13%", RATE_13);
        material(MATERIAL_ZERO, "TM-MAT0", "价税模式测试物料 未维护税率", null);
        if (warehouseMapper.selectById(WH) == null) {
            BaseWarehouse warehouse = new BaseWarehouse();
            warehouse.setId(WH);
            warehouse.setCode("TM-WH");
            warehouse.setName("价税模式测试仓");
            warehouse.setStatus("ENABLED");
            warehouse.setDeleted(false);
            warehouseMapper.insert(warehouse);
        }
        // 出库需要结存：100 件 @ 成本 10.00
        BigDecimal onHand = jdbc.queryForObject(
                "SELECT COALESCE(SUM(quantity), 0) FROM inv_stock WHERE material_id = ?", BigDecimal.class, MATERIAL);
        if (onHand == null || onHand.compareTo(new BigDecimal("1000")) < 0) {
            inventoryService.increase(MATERIAL, WH, new BigDecimal("1000"), new BigDecimal("10"),
                    "PUR_IN", "M146-TEST", 1L, "M146-INIT");
            inventoryService.increase(MATERIAL_ZERO, WH, new BigDecimal("1000"), new BigDecimal("10"),
                    "PUR_IN", "M146-TEST", 2L, "M146-INIT-Z");
            inventoryService.increase(MATERIAL, WH, new BigDecimal("1000"), new BigDecimal("10"),
                    "PUR_IN", "M146-TEST", 3L, "M146-INIT2");
        }
    }

    private void material(Long id, String code, String name, BigDecimal rate) {
        BaseMaterial existing = materialMapper.selectById(id);
        if (existing != null) {
            // 跨用例不清 base_material：税率必须回到本类期望值（与 M145 测试同处理）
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
