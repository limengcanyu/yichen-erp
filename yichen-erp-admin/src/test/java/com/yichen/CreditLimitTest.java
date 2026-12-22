package com.yichen;

import com.yichen.base.controller.BaseCustomerController;
import com.yichen.base.dto.CustomerCreditRequest;
import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.ArapCreateRequest;
import com.yichen.finance.dto.SettleRequest;
import com.yichen.finance.service.ArapService;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.service.InventoryService;
import com.yichen.sales.dto.CreditCheckResult;
import com.yichen.sales.dto.CreditViewPage;
import com.yichen.sales.dto.CreditViewRow;
import com.yichen.sales.dto.DeliveryRequest;
import com.yichen.sales.dto.SalesOrderRequest;
import com.yichen.sales.dto.SalesReturnCreateRequest;
import com.yichen.sales.service.SalesCreditService;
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

import static org.junit.jupiter.api.Assertions.*;

/**
 * M47 客户信用额度与逾期管控（见 docs/credit-limit-design.md）。
 *
 * <p>被锁死的口径：
 * <ul>
 *   <li>① 额度 0 = 不控（SAP：未维护额度即不检查）；</li>
 *   <li>② 敞口 = 未结应收 + 已审核未交订单，两段都要算；</li>
 *   <li>③ 订单审核排除自身、出库审核不加本单（写反的症状是「额度刚好够却被拒」）；</li>
 *   <li>④ 退货释放额度（信用口径不认 returned_qty，见设计 §5③）；</li>
 *   <li>⑤ 逾期阈值命中直接拒，<b>与 WARN/BLOCK 无关</b>；阈值 0 不启用；</li>
 *   <li>⑥ 三个检查点：submit / markApproved / 出库 markApproved；草稿不查、在审不占额度；</li>
 *   <li>⑦ 校验在写操作之前：拒单时状态与库存都不动。</li>
 * </ul>
 */
class CreditLimitTest extends PostgresIntegrationTest {

    private static final Long CUSTOMER = 884301L;
    private static final Long CUSTOMER_B = 884302L;
    private static final Long CUSTOMER_C = 884303L;
    private static final Long MATERIAL = 884304L;
    private static final Long WAREHOUSE = 884305L;

    @Autowired private SalesOrderService orderService;
    @Autowired private SalesDeliveryService deliveryService;
    @Autowired private SalesReturnService returnService;
    @Autowired private SalesCreditService creditService;
    @Autowired private ArapService arapService;
    @Autowired private InventoryService inventoryService;
    @Autowired private BaseCustomerController customerController;

    @Autowired private BaseCustomerMapper customerMapper;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        as(1L);
        seedBaseData();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    // ---------------- R1 额度 ----------------

    @Test
    @DisplayName("额度 0 = 不控：任意金额都能提交并审批通过（口径①）")
    void zeroLimitNotControlled() {
        customer(CUSTOMER, "CL-C1", "信用客户一", "0", "BLOCK", 0);
        stock("1");

        Long orderId = order(CUSTOMER, "1000", "1", true);
        assertEquals("APPROVED", orderStatus(orderId));
        assertEquals("NONE", creditService.check(CUSTOMER, new BigDecimal("1000"), null).getLevel());
    }

    @Test
    @DisplayName("WARN 超限：提交与审批都放行，level=WARN 且文案含超出金额（口径①）")
    void warnOverLimitStillAllowed() {
        customer(CUSTOMER, "CL-C1", "信用客户一", "50", "WARN", 0);
        stock("1");

        Long orderId = order(CUSTOMER, "60", "1", false);
        // 草稿不占额度：本单 60 对额度 50 → 超 10，WARN 放行
        CreditCheckResult r = creditService.check(CUSTOMER, new BigDecimal("60"), orderId);
        assertEquals("WARN", r.getLevel());
        assertTrue(r.isAllowed(), "WARN 必须放行");
        assertTrue(r.getMessage().contains("超出 ¥10.00"), r.getMessage());

        orderService.submit(orderId);
        assertEquals("SUBMITTED", orderStatus(orderId), "WARN 只提示不拦");
        orderService.approve(orderId);
        assertEquals("APPROVED", orderStatus(orderId));
    }

    @Test
    @DisplayName("BLOCK 超限：提交直接拒 30005，单据仍是草稿（口径⑦）")
    void blockOverLimitRejectedOnSubmit() {
        customer(CUSTOMER, "CL-C1", "信用客户一", "50", "BLOCK", 0);
        stock("1");

        Long orderId = order(CUSTOMER, "60", "1", false);
        BusinessException e = assertThrows(BusinessException.class, () -> orderService.submit(orderId));
        assertEquals(ErrorCode.CREDIT_LIMIT_EXCEEDED.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("额度 ¥50.00"), e.getMessage());
        assertTrue(e.getMessage().contains("超出 ¥10.00"), e.getMessage());
        assertEquals("DRAFT", orderStatus(orderId), "拒单时状态不动");
    }

    @Test
    @DisplayName("BLOCK 额度内（刚好等于额度）：提交与审批通过")
    void blockWithinLimitAllowed() {
        customer(CUSTOMER, "CL-C1", "信用客户一", "100", "BLOCK", 0);
        stock("1");

        Long orderId = order(CUSTOMER, "100", "1", true);
        assertEquals("APPROVED", orderStatus(orderId));
    }

    @Test
    @DisplayName("审批前额度被调低：markApproved 抛 30005，状态仍 SUBMITTED（口径⑥）")
    void creditDroppedBeforeApproveRejected() {
        customer(CUSTOMER, "CL-C1", "信用客户一", "200", "BLOCK", 0);
        stock("1");

        Long orderId = order(CUSTOMER, "150", "1", false);
        orderService.submit(orderId);
        assertEquals("SUBMITTED", orderStatus(orderId));

        jdbc.update("UPDATE base_customer SET credit_limit = 100 WHERE id = ?", CUSTOMER);

        BusinessException e = assertThrows(BusinessException.class, () -> orderService.approve(orderId));
        assertEquals(ErrorCode.CREDIT_LIMIT_EXCEEDED.getCode(), e.getCode());
        assertEquals("SUBMITTED", orderStatus(orderId), "审批人还能驳回，状态必须停在 SUBMITTED");
    }

    @Test
    @DisplayName("已审核订单占额度：60 已占，新单 40 通过、41 被拒（口径②）")
    void existingExposureCountsForNewOrder() {
        customer(CUSTOMER, "CL-C1", "信用客户一", "100", "BLOCK", 0);
        stock("1");

        Long first = order(CUSTOMER, "60", "1", true);
        assertEquals("APPROVED", orderStatus(first));

        Long second = order(CUSTOMER, "40", "1", false);
        orderService.submit(second);
        assertEquals("SUBMITTED", orderStatus(second), "60 + 40 = 100，刚好等于额度");

        Long third = order(CUSTOMER, "41", "1", false);
        BusinessException e = assertThrows(BusinessException.class, () -> orderService.submit(third));
        assertTrue(e.getMessage().contains("已占用 ¥60.00"), e.getMessage());
    }

    // ---------------- 出库闸 ----------------

    @Test
    @DisplayName("出库不加本单金额：额度 100、订单 100，出库审批通过（口径③）")
    void deliveryWithinLimitNotDoubleCounted() {
        customer(CUSTOMER, "CL-C1", "信用客户一", "100", "BLOCK", 0);
        stock("1");

        Long orderId = order(CUSTOMER, "100", "1", true);
        Long orderItemId = orderItemId(orderId);
        Long deliveryId = delivery(orderId, orderItemId, "100", false);
        deliveryService.approve(deliveryId);

        assertEquals("APPROVED", deliveryStatus(deliveryId));
        assertDecimal("0", stockQty(), "库存 100 − 100");
    }

    @Test
    @DisplayName("出库前额度被调低：出库审批拒 30005，库存与已发数量都不动（口径⑦）")
    void deliveryRejectedWhenLimitLowered() {
        customer(CUSTOMER, "CL-C1", "信用客户一", "100", "BLOCK", 0);
        stock("1");

        Long orderId = order(CUSTOMER, "100", "1", true);
        Long orderItemId = orderItemId(orderId);
        Long deliveryId = delivery(orderId, orderItemId, "100", false);

        jdbc.update("UPDATE base_customer SET credit_limit = 50 WHERE id = ?", CUSTOMER);

        BusinessException e = assertThrows(BusinessException.class, () -> deliveryService.approve(deliveryId));
        assertEquals(ErrorCode.CREDIT_LIMIT_EXCEEDED.getCode(), e.getCode());
        assertDecimal("100", stockQty(), "扣库存之前就被拦下");
        assertDecimal("0", orderDeliveredQty(orderItemId), "已发数量未回写");
    }

    // ---------------- 应收侧 ----------------

    @Test
    @DisplayName("已核销应收不占敞口：核销前 50 被拒、核销后通过（口径②）")
    void settledReceivableFreesCredit() {
        customer(CUSTOMER, "CL-C1", "信用客户一", "100", "BLOCK", 0);
        stock("1");
        Long receivableId = receivable(CUSTOMER, "100", LocalDate.now().plusDays(30));

        Long blocked = order(CUSTOMER, "50", "1", false);
        assertThrows(BusinessException.class, () -> orderService.submit(blocked));

        arapService.settle("RECEIVE", receivableId, settle("100"));

        Long allowed = order(CUSTOMER, "50", "1", false);
        orderService.submit(allowed);
        assertEquals("SUBMITTED", orderStatus(allowed));
    }

    @Test
    @DisplayName("部分核销按净额算：应收 100 核销 60 → 敞口 40，60 的单通过、61 的被拒")
    void partiallySettledUsesNet() {
        customer(CUSTOMER, "CL-C1", "信用客户一", "100", "BLOCK", 0);
        stock("1");
        Long receivableId = receivable(CUSTOMER, "100", LocalDate.now().plusDays(30));
        arapService.settle("RECEIVE", receivableId, settle("60"));

        Long ok = order(CUSTOMER, "60", "1", false);
        orderService.submit(ok);
        assertEquals("SUBMITTED", orderStatus(ok));

        Long no = order(CUSTOMER, "61", "1", false);
        BusinessException e = assertThrows(BusinessException.class, () -> orderService.submit(no));
        assertTrue(e.getMessage().contains("已占用 ¥40.00"), e.getMessage());
    }

    @Test
    @DisplayName("退货释放额度：发满 100 后退 40 → 应收 60、订单余量 0，新单 40 通过（口径④）")
    void returnReleasesCredit() {
        customer(CUSTOMER, "CL-C1", "信用客户一", "100", "BLOCK", 0);
        stock("1");

        Long orderId = order(CUSTOMER, "100", "1", true);
        Long orderItemId = orderItemId(orderId);
        Long deliveryId = delivery(orderId, orderItemId, "100", false);
        deliveryService.approve(deliveryId);
        Long deliveryItemId = jdbc.queryForObject(
                "SELECT id FROM sales_delivery_item WHERE delivery_id = ? ORDER BY id LIMIT 1",
                Long.class, deliveryId);

        // 发满后敞口 100，新单 10 被拒
        Long blocked = order(CUSTOMER, "10", "1", false);
        assertThrows(BusinessException.class, () -> orderService.submit(blocked));
        assertDecimal("100", receivableAmount(deliveryId), "出库生成应收 100");

        // 退 40：应收 60、订单余量 0（quantity − delivered，不认 returned）
        returnService.approve(returnService.create(returnRequest(deliveryId, deliveryItemId, "40")).getId());
        assertDecimal("60", receivableAmount(deliveryId), "应收冲减到 60");
        assertDecimal("0", remainingAmount(deliveryId), "订单余量 0：已发满，退货不占额度");

        Long ok = order(CUSTOMER, "40", "1", false);
        orderService.submit(ok);
        assertEquals("SUBMITTED", orderStatus(ok), "60 + 40 = 100，刚好等于额度");
    }

    // ---------------- R2 逾期 ----------------

    @Test
    @DisplayName("逾期命中阈值：额度 0 也照样拒（逾期与 WARN/BLOCK 无关），文案点名天数（口径⑤）")
    void overdueBlocks() {
        customer(CUSTOMER, "CL-C1", "信用客户一", "0", "BLOCK", 30);
        stock("1");
        receivable(CUSTOMER, "200", LocalDate.now().minusDays(40));

        Long orderId = order(CUSTOMER, "10", "1", false);
        BusinessException e = assertThrows(BusinessException.class, () -> orderService.submit(orderId));
        assertEquals(ErrorCode.CREDIT_LIMIT_EXCEEDED.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("最长逾期 40 天"), e.getMessage());
        assertTrue(e.getMessage().contains("¥200.00"), e.getMessage());
        assertEquals("DRAFT", orderStatus(orderId));

        assertEquals("OVERDUE", creditService.check(CUSTOMER, BigDecimal.ZERO, null).getLevel());
    }

    @Test
    @DisplayName("逾期阈值 0 = 不启用：逾期 40 天仍可下单（口径⑤）")
    void overdueThresholdZeroNotBlocked() {
        customer(CUSTOMER, "CL-C1", "信用客户一", "0", "BLOCK", 0);
        stock("1");
        receivable(CUSTOMER, "200", LocalDate.now().minusDays(40));

        Long orderId = order(CUSTOMER, "10", "1", true);
        assertEquals("APPROVED", orderStatus(orderId));
        CreditCheckResult r = creditService.check(CUSTOMER, BigDecimal.ZERO, null);
        assertEquals(40, r.getOverdueDays(), "逾期天数照常透出，只是不拦");
    }

    // ---------------- 视图与额度接口 ----------------

    @Test
    @DisplayName("视图汇总：onlyOver 只回超限客户（usageRate 150）、onlyOverdue 只回逾期客户")
    void viewSummaryAndFilters() {
        customer(CUSTOMER, "CL-A", "超限客户", "100", "BLOCK", 0);
        customer(CUSTOMER_B, "CL-B", "正常客户", "100", "BLOCK", 0);
        customer(CUSTOMER_C, "CL-C", "逾期客户", "0", "BLOCK", 0);
        receivable(CUSTOMER, "150", LocalDate.now().plusDays(30));
        receivable(CUSTOMER_B, "20", LocalDate.now().plusDays(30));
        receivable(CUSTOMER_C, "30", LocalDate.now().minusDays(1));

        CreditViewPage all = creditService.view(1, 20, "CL-", false, false);
        assertEquals(3, all.getTotal());

        CreditViewPage over = creditService.view(1, 20, "CL-", true, false);
        assertEquals(1, over.getTotal(), "只有 CL-A 超限");
        CreditViewRow row = over.getRecords().get(0);
        assertEquals("CL-A", row.getCode());
        assertDecimal("150", row.getExposure(), "敞口 = 未结应收 150");
        assertDecimal("-50", row.getAvailable(), "可用为负要如实显示");
        assertDecimal("150", row.getUsageRate(), "占用率允许 &gt; 100");

        CreditViewPage overdue = creditService.view(1, 20, "CL-", false, true);
        assertEquals(1, overdue.getTotal(), "只有 CL-C 逾期");
        assertEquals("CL-C", overdue.getRecords().get(0).getCode());
        assertEquals(1, overdue.getRecords().get(0).getMaxOverdueDays());

        CreditViewRow.Detail detail = creditService.detail(CUSTOMER);
        assertEquals(1, detail.getReceivables().size());
        assertEquals(0, detail.getReceivables().get(0).getOverdueDays(), "未到期不算逾期");
    }

    @Test
    @DisplayName("额度接口校验：负数 / 非法级别 / 阈值越界都拒，正常值落三列")
    void creditUpdateValidation() {
        customer(CUSTOMER, "CL-C1", "信用客户一", "0", "BLOCK", 0);

        assertThrows(BusinessException.class, () -> customerController.updateCredit(CUSTOMER, creditReq("-1", "BLOCK", 0)));
        assertThrows(BusinessException.class, () -> customerController.updateCredit(CUSTOMER, creditReq("100", "NONE", 0)));
        assertThrows(BusinessException.class, () -> customerController.updateCredit(CUSTOMER, creditReq("100", "BLOCK", 400)));

        customerController.updateCredit(CUSTOMER, creditReq("8888", "WARN", 45));
        BaseCustomer saved = customerMapper.selectById(CUSTOMER);
        assertDecimal("8888", saved.getCreditLimit(), "额度");
        assertEquals("WARN", saved.getCreditCheck());
        assertEquals(45, saved.getCreditOverdueDays());
    }

    // ---------------- 造数 ----------------

    private void customer(Long id, String code, String name, String limit, String check, int overdueDays) {
        BaseCustomer c = new BaseCustomer();
        c.setId(id);
        c.setCode(code);
        c.setName(name);
        c.setStatus("ENABLED");
        c.setDeleted(false);
        c.setCreditLimit(new BigDecimal(limit));
        c.setCreditCheck(check);
        c.setCreditOverdueDays(overdueDays);
        c.setCreditDays(30);
        customerMapper.insert(c);
    }

    private void stock(String price) {
        jdbc.update("DELETE FROM inv_stock WHERE material_id = ?", MATERIAL);
        jdbc.update("DELETE FROM inv_transaction WHERE material_id = ?", MATERIAL);
        inventoryService.increase(MATERIAL, WAREHOUSE, new BigDecimal("100"), new BigDecimal(price),
                "PUR_IN", "M47-TEST", 1L, "M47-INIT");
    }

    /** 建一张销售订单；approved=true 时直接提交+审批到位（占额度） */
    private Long order(Long customerId, String qty, String price, boolean approved) {
        SalesOrderRequest req = new SalesOrderRequest();
        req.setCustomerId(customerId);
        req.setOrderDate(LocalDate.now());
        SalesOrderRequest.Item item = new SalesOrderRequest.Item();
        item.setMaterialId(MATERIAL);
        item.setQuantity(new BigDecimal(qty));
        item.setPrice(new BigDecimal(price));
        req.setItems(List.of(item));
        Long id = orderService.create(req).getId();
        if (approved) {
            orderService.submit(id);
            orderService.approve(id);
        }
        return id;
    }

    /** 建一张出库单；approved=true 时直接审核（会扣库存、生成应收） */
    private Long delivery(Long orderId, Long orderItemId, String qty, boolean approved) {
        DeliveryRequest req = new DeliveryRequest();
        req.setOrderId(orderId);
        req.setWarehouseId(WAREHOUSE);
        req.setDeliveryDate(LocalDate.now());
        DeliveryRequest.Item line = new DeliveryRequest.Item();
        line.setOrderItemId(orderItemId);
        line.setQuantity(new BigDecimal(qty));
        req.setItems(List.of(line));
        Long id = deliveryService.create(req).getId();
        if (approved) {
            deliveryService.approve(id);
        }
        return id;
    }

    private SalesReturnCreateRequest returnRequest(Long deliveryId, Long deliveryItemId, String qty) {
        SalesReturnCreateRequest req = new SalesReturnCreateRequest();
        req.setDeliveryId(deliveryId);
        req.setReturnDate(LocalDate.now());
        req.setReturnReason("QUALITY");
        req.setItems(new ArrayList<>());
        SalesReturnCreateRequest.Item item = new SalesReturnCreateRequest.Item();
        item.setDeliveryItemId(deliveryItemId);
        item.setQuantity(new BigDecimal(qty));
        req.getItems().add(item);
        return req;
    }

    private Long receivable(Long customerId, String amount, LocalDate dueDate) {
        ArapCreateRequest req = new ArapCreateRequest();
        req.setPartnerId(customerId);
        req.setBizType("M47-TEST");
        req.setBizId(customerId * 10 + receivableSeq++);
        req.setBizNo("M47-AR-" + receivableSeq);
        req.setAmount(new BigDecimal(amount));
        req.setDueDate(dueDate);
        return arapService.ensureReceivable(req).getId();
    }

    private SettleRequest settle(String amount) {
        SettleRequest req = new SettleRequest();
        req.setAmount(new BigDecimal(amount));
        req.setSettleDate(LocalDate.now());
        req.setMethod("BANK");
        return req;
    }

    private CustomerCreditRequest creditReq(String limit, String check, int overdueDays) {
        CustomerCreditRequest req = new CustomerCreditRequest();
        req.setCreditLimit(new BigDecimal(limit));
        req.setCreditCheck(check);
        req.setCreditOverdueDays(overdueDays);
        return req;
    }

    // ---------------- 查询 ----------------

    private String orderStatus(Long orderId) {
        return jdbc.queryForObject("SELECT status FROM sales_order WHERE id = ?", String.class, orderId);
    }

    private String deliveryStatus(Long deliveryId) {
        return jdbc.queryForObject("SELECT status FROM sales_delivery WHERE id = ?", String.class, deliveryId);
    }

    private Long orderItemId(Long orderId) {
        return jdbc.queryForObject(
                "SELECT id FROM sales_order_item WHERE order_id = ? ORDER BY id LIMIT 1", Long.class, orderId);
    }

    private BigDecimal stockQty() {
        return jdbc.queryForObject(
                "SELECT COALESCE(SUM(quantity), 0) FROM inv_stock WHERE material_id = ?", BigDecimal.class, MATERIAL);
    }

    private BigDecimal orderDeliveredQty(Long orderItemId) {
        return jdbc.queryForObject(
                "SELECT COALESCE(delivered_qty, 0) FROM sales_order_item WHERE id = ?", BigDecimal.class, orderItemId);
    }

    private BigDecimal receivableAmount(Long deliveryId) {
        return jdbc.queryForObject(
                "SELECT amount FROM fin_receivable WHERE biz_type = 'SALES_DELIVERY' AND biz_id = ?",
                BigDecimal.class, deliveryId);
    }

    /** 该出库单所属订单的全部剩余量（quantity − delivered），用于断言「退货后不再占额度」 */
    private BigDecimal remainingAmount(Long deliveryId) {
        return jdbc.queryForObject(
                "SELECT COALESCE(SUM(o.quantity - COALESCE(o.delivered_qty, 0)), 0) "
                        + "FROM sales_order_item o JOIN sales_delivery_item d ON d.order_item_id = o.id "
                        + "WHERE d.delivery_id = ?", BigDecimal.class, deliveryId);
    }

    private int receivableSeq = 1;

    private void assertDecimal(String want, BigDecimal actual, String message) {
        assertNotNull(actual, message + "：取不到值");
        assertEquals(0, new BigDecimal(want).compareTo(actual),
                message + "（期望 " + want + "，实际 " + actual.toPlainString() + "）");
    }

    private void as(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId, null,
                        List.of(new SimpleGrantedAuthority("sales:credit"),
                                new SimpleGrantedAuthority("sales:credit:edit"),
                                new SimpleGrantedAuthority("base:customer"))));
    }

    private void seedBaseData() {
        if (materialMapper.selectById(MATERIAL) == null) {
            BaseMaterial material = new BaseMaterial();
            material.setId(MATERIAL);
            material.setCode("M47-MAT");
            material.setName("信用测试物料");
            material.setUnit("PCS");
            material.setStatus("ENABLED");
            material.setDeleted(false);
            materialMapper.insert(material);
        }
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse warehouse = new BaseWarehouse();
            warehouse.setId(WAREHOUSE);
            warehouse.setCode("M47-WH");
            warehouse.setName("信用测试仓");
            warehouse.setStatus("ENABLED");
            warehouse.setDeleted(false);
            warehouseMapper.insert(warehouse);
        }
    }
}
