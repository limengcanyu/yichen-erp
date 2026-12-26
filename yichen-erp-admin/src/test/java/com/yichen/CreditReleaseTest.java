package com.yichen;

import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.ArapCreateRequest;
import com.yichen.finance.service.ArapService;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.service.InventoryService;
import com.yichen.sales.dto.CreditReleaseSaveRequest;
import com.yichen.sales.dto.DeliveryRequest;
import com.yichen.sales.dto.SalesOrderRequest;
import com.yichen.sales.entity.SalesCreditRelease;
import com.yichen.sales.service.CreditReleaseService;
import com.yichen.sales.service.SalesDeliveryService;
import com.yichen.sales.service.SalesOrderService;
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
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M103 客户信用放行（见 docs/credit-release-design.md）。
 *
 * <p>被锁死的口径：
 * <ul>
 *   <li>① 一客户 + 一张销售订单；只豁免「额度超限」，<b>逾期阈值仍拦</b>（R2/D2）；</li>
 *   <li>② 生效 = {@code APPROVED} + 未过期 + 未删除，三个条件缺一不可（§5②）；</li>
 *   <li>③ 过期不落 EXPIRED，由「建单时自动关闭旧单」解决一单一张（Q5 附）；</li>
 *   <li>④ 建单要求「当前确实超额」且客户不是被逾期阈值拦下的（§3）；</li>
 *   <li>⑤ 已提交的单据只能撤销不能删（坑 18）。</li>
 * </ul>
 */
class CreditReleaseTest extends PostgresIntegrationTest {

    private static final Long CUSTOMER = 884401L;
    private static final Long CUSTOMER_B = 884402L;
    private static final Long MATERIAL = 884403L;
    private static final Long WAREHOUSE = 884404L;

    @Autowired private CreditReleaseService releaseService;
    @Autowired private SalesOrderService orderService;
    @Autowired private SalesDeliveryService deliveryService;
    @Autowired private ArapService arapService;
    @Autowired private InventoryService inventoryService;

    @Autowired private BaseCustomerMapper customerMapper;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;

    private int seq = 1;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        as(1L);
        seedBaseData();
        jdbc.update("DELETE FROM sal_credit_release");
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    // ---------------- 建单校验 ----------------

    @Test
    @DisplayName("T1 超额订单建单：单号 RL…，四个金额快照与当下敞口/额度一致")
    void createOk() {
        customer(CUSTOMER, "RL-C1", "放行客户一", "100", 0);
        stock("1");
        receivable(CUSTOMER, "60", LocalDate.now().plusDays(30));

        Long orderId = order(CUSTOMER, "60", "1");
        SalesCreditRelease release = releaseService.create(req(orderId, null, "客户是老客户，先发货"));

        assertTrue(release.getDocNo().startsWith("RL"), release.getDocNo());
        assertEquals(SalesCreditRelease.STATUS_DRAFT, release.getStatus());
        assertDecimal("100", release.getLimitAmount());
        assertDecimal("60", release.getExposureAmount(), "敞口 = 未结应收 60（草稿订单还不占）");
        assertDecimal("60", release.getOrderAmount());
        assertDecimal("20", release.getReleaseAmount(), "60 + 60 − 100 = 20");
        assertEquals(LocalDate.now().plusDays(7), release.getValidUntil(), "缺省 +7 天");
        assertFalse(release.getEffective(), "草稿不生效");
    }

    @Test
    @DisplayName("T2 未超额建单：拒 10001「当前未超额，无需放行」")
    void notOverRejected() {
        customer(CUSTOMER, "RL-C1", "放行客户一", "1000", 0);
        stock("1");
        Long orderId = order(CUSTOMER, "10", "1");

        BusinessException e = assertThrows(BusinessException.class,
                () -> releaseService.create(req(orderId, null, "客户是老客户，先发货")));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("当前未超额"), e.getMessage());
    }

    @Test
    @DisplayName("T3 额度 0（不控）建单：拒 10001，文案指明「没有可放行的拦截」")
    void zeroLimitRejected() {
        customer(CUSTOMER, "RL-C1", "放行客户一", "0", 0);
        stock("1");
        Long orderId = order(CUSTOMER, "60", "1");

        BusinessException e = assertThrows(BusinessException.class,
                () -> releaseService.create(req(orderId, null, "客户是老客户，先发货")));
        assertTrue(e.getMessage().contains("未设信用额度"), e.getMessage());
    }

    @Test
    @DisplayName("T4 被逾期阈值拦下时建单：拒 10001，文案指向「放行单不豁免逾期」")
    void overdueCustomerCannotCreate() {
        customer(CUSTOMER, "RL-C1", "放行客户一", "100", 30);
        stock("1");
        receivable(CUSTOMER, "200", LocalDate.now().minusDays(40));
        Long orderId = order(CUSTOMER, "60", "1");

        BusinessException e = assertThrows(BusinessException.class,
                () -> releaseService.create(req(orderId, null, "客户是老客户，先发货")));
        assertTrue(e.getMessage().contains("不豁免逾期"), e.getMessage());
    }

    @Test
    @DisplayName("T5 一单一张：草稿不占位（可并存），提交第二张时拒 10001 并点名已有单号")
    void duplicateRejected() {
        customer(CUSTOMER, "RL-C1", "放行客户一", "100", 0);
        stock("1");
        receivable(CUSTOMER, "60", LocalDate.now().plusDays(30));
        Long orderId = order(CUSTOMER, "60", "1");

        SalesCreditRelease first = releaseService.create(req(orderId, null, "客户是老客户，先发货"));
        releaseService.submit(first.getId());

        // 草稿不占位：部分唯一索引只覆盖 SUBMITTED/APPROVED（与「草稿不占额度」同一套口径）
        SalesCreditRelease second = releaseService.create(req(orderId, null, "再来一张试试能不能绕开"));
        assertEquals(SalesCreditRelease.STATUS_DRAFT, second.getStatus());

        BusinessException e = assertThrows(BusinessException.class,
                () -> releaseService.submit(second.getId()));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains(first.getDocNo()), e.getMessage());
        assertEquals(SalesCreditRelease.STATUS_DRAFT, releaseService.detail(second.getId()).getStatus(),
                "被拒的提交不能把状态改成 SUBMITTED");
    }

    // ---------------- 状态机与审批 ----------------

    @Test
    @DisplayName("T6 提交：状态 SUBMITTED；未审批时订单仍被拦（在审不生效，T14）")
    void submitMovesToSubmitted() {
        customer(CUSTOMER, "RL-C1", "放行客户一", "100", 0);
        stock("1");
        receivable(CUSTOMER, "60", LocalDate.now().plusDays(30));
        Long orderId = order(CUSTOMER, "60", "1");

        SalesCreditRelease release = releaseService.create(req(orderId, null, "客户是老客户，先发货"));
        releaseService.submit(release.getId());

        assertEquals(SalesCreditRelease.STATUS_SUBMITTED, releaseService.detail(release.getId()).getStatus());
        BusinessException e = assertThrows(BusinessException.class, () -> orderService.submit(orderId));
        assertEquals(ErrorCode.CREDIT_LIMIT_EXCEEDED.getCode(), e.getCode());
    }

    @Test
    @DisplayName("T7 审批通过：APPROVED + approvedAt 非空 + effective=true")
    void approveEffective() {
        customer(CUSTOMER, "RL-C1", "放行客户一", "100", 0);
        stock("1");
        receivable(CUSTOMER, "60", LocalDate.now().plusDays(30));
        Long orderId = order(CUSTOMER, "60", "1");

        SalesCreditRelease release = releaseService.create(req(orderId, null, "客户是老客户，先发货"));
        releaseService.submit(release.getId());
        releaseService.approve(release.getId());

        SalesCreditRelease approved = releaseService.detail(release.getId());
        assertEquals(SalesCreditRelease.STATUS_APPROVED, approved.getStatus());
        assertNotNull(approved.getApprovedAt());
        assertTrue(approved.getEffective());
    }

    @Test
    @DisplayName("T8 驳回：REJECTED，订单提交仍 30005（失败路径也必须写状态）")
    void rejectKeepsBlocked() {
        customer(CUSTOMER, "RL-C1", "放行客户一", "100", 0);
        stock("1");
        receivable(CUSTOMER, "60", LocalDate.now().plusDays(30));
        Long orderId = order(CUSTOMER, "60", "1");

        SalesCreditRelease release = releaseService.create(req(orderId, null, "客户是老客户，先发货"));
        releaseService.submit(release.getId());
        releaseService.reject(release.getId(), "不同意先发");

        assertEquals(SalesCreditRelease.STATUS_REJECTED, releaseService.detail(release.getId()).getStatus());
        assertThrows(BusinessException.class, () -> orderService.submit(orderId));
    }

    // ---------------- 命中判定 ----------------

    @Test
    @DisplayName("T9 订单提交命中放行：超额订单 submit 通过（状态 SUBMITTED）")
    void orderSubmitHitsRelease() {
        customer(CUSTOMER, "RL-C1", "放行客户一", "100", 0);
        stock("1");
        receivable(CUSTOMER, "60", LocalDate.now().plusDays(30));
        Long orderId = order(CUSTOMER, "60", "1");

        SalesCreditRelease release = releaseService.create(req(orderId, null, "客户是老客户，先发货"));
        releaseService.submit(release.getId());
        releaseService.approve(release.getId());

        orderService.submit(orderId);
        assertEquals("SUBMITTED", orderStatus(orderId), "有生效放行单，额度闸放行");
    }

    @Test
    @DisplayName("T10 出库命中放行：releaseOrderId 正确传到出库闸（传 null 的症状是「订单批了发货照样拦」）")
    void deliveryHitsRelease() {
        customer(CUSTOMER, "RL-C1", "放行客户一", "100", 0);
        stock("100");
        receivable(CUSTOMER, "60", LocalDate.now().plusDays(30));
        Long orderId = order(CUSTOMER, "60", "1");

        SalesCreditRelease release = releaseService.create(req(orderId, null, "客户是老客户，先发货"));
        releaseService.submit(release.getId());
        releaseService.approve(release.getId());

        orderService.submit(orderId);
        orderService.approve(orderId);
        assertEquals("APPROVED", orderStatus(orderId));

        Long deliveryId = delivery(orderId, orderItemId(orderId), "60");
        // 此刻敞口 = 应收 60 + 订单余量 60 = 120 > 额度 100，无放行单必被拦；有放行单放行
        deliveryService.approve(deliveryId);
        assertEquals("APPROVED", deliveryStatus(deliveryId));
        assertDecimal("40", stockQty(), "库存 100 − 60");
    }

    @Test
    @DisplayName("T11 过期失效：valid_until 改为昨天 → 订单提交 30005（读时判定，不靠状态）")
    void expiredInvalid() {
        customer(CUSTOMER, "RL-C1", "放行客户一", "100", 0);
        stock("1");
        receivable(CUSTOMER, "60", LocalDate.now().plusDays(30));
        Long orderId = order(CUSTOMER, "60", "1");

        SalesCreditRelease release = releaseService.create(req(orderId, null, "客户是老客户，先发货"));
        releaseService.submit(release.getId());
        releaseService.approve(release.getId());
        jdbc.update("UPDATE sal_credit_release SET valid_until = ? WHERE id = ?",
                LocalDate.now().minusDays(1), release.getId());

        BusinessException e = assertThrows(BusinessException.class, () -> orderService.submit(orderId));
        assertEquals(ErrorCode.CREDIT_LIMIT_EXCEEDED.getCode(), e.getCode());
        assertFalse(releaseService.detail(release.getId()).getEffective());
    }

    @Test
    @DisplayName("T12 过期后重建：旧单自动 CLOSED（close_reason 含「已过期」），新单可建并生效")
    void expiredRebuildClosesOld() {
        customer(CUSTOMER, "RL-C1", "放行客户一", "100", 0);
        stock("1");
        receivable(CUSTOMER, "60", LocalDate.now().plusDays(30));
        Long orderId = order(CUSTOMER, "60", "1");

        SalesCreditRelease first = releaseService.create(req(orderId, null, "客户是老客户，先发货"));
        releaseService.submit(first.getId());
        releaseService.approve(first.getId());
        jdbc.update("UPDATE sal_credit_release SET valid_until = ? WHERE id = ?",
                LocalDate.now().minusDays(1), first.getId());

        SalesCreditRelease second = releaseService.create(req(orderId, null, "上一张过期了，重新申请一次"));
        SalesCreditRelease old = releaseService.detail(first.getId());
        assertEquals(SalesCreditRelease.STATUS_CLOSED, old.getStatus(), "过期单必须被写路径关掉，否则占着唯一索引");
        assertTrue(old.getCloseReason().contains("已过期"), old.getCloseReason());
        assertNotEquals(first.getDocNo(), second.getDocNo());

        releaseService.submit(second.getId());
        releaseService.approve(second.getId());
        orderService.submit(orderId);
        assertEquals("SUBMITTED", orderStatus(orderId));
    }

    @Test
    @DisplayName("T13 逾期不豁免：放行单生效后客户逾期 → 仍 30005，文案含「不豁免逾期」")
    void overdueNotWaivedByRelease() {
        customer(CUSTOMER, "RL-C1", "放行客户一", "100", 30);
        stock("1");
        receivable(CUSTOMER, "60", LocalDate.now().plusDays(30));
        Long orderId = order(CUSTOMER, "60", "1");

        SalesCreditRelease release = releaseService.create(req(orderId, null, "客户是老客户，先发货"));
        releaseService.submit(release.getId());
        releaseService.approve(release.getId());

        // 放行单批下来之后客户才逾期（建单时不能逾期，否则 T4 就拒了）
        receivable(CUSTOMER, "80", LocalDate.now().minusDays(45));

        BusinessException e = assertThrows(BusinessException.class, () -> orderService.submit(orderId));
        assertEquals(ErrorCode.CREDIT_LIMIT_EXCEEDED.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("不豁免逾期"), e.getMessage());
        assertEquals("DRAFT", orderStatus(orderId));
    }

    // ---------------- 撤销 / 删除 ----------------

    @Test
    @DisplayName("T15 撤销生效单：订单提交回到 30005；重复撤销 30002")
    void closeInvalidates() {
        customer(CUSTOMER, "RL-C1", "放行客户一", "100", 0);
        stock("1");
        receivable(CUSTOMER, "60", LocalDate.now().plusDays(30));
        Long orderId = order(CUSTOMER, "60", "1");

        SalesCreditRelease release = releaseService.create(req(orderId, null, "客户是老客户，先发货"));
        releaseService.submit(release.getId());
        releaseService.approve(release.getId());
        releaseService.close(release.getId(), "老板改主意了");

        assertEquals(SalesCreditRelease.STATUS_CLOSED, releaseService.detail(release.getId()).getStatus());
        assertThrows(BusinessException.class, () -> orderService.submit(orderId));

        BusinessException e = assertThrows(BusinessException.class,
                () -> releaseService.close(release.getId(), "再撤一次"));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e.getCode());
    }

    @Test
    @DisplayName("T16 删除规则与契约：DRAFT 可删、SUBMITTED 删 30002；有效期超 30 天 / 缺理由 / 订单不存在 10001")
    void deleteAndValidation() {
        customer(CUSTOMER, "RL-C1", "放行客户一", "100", 0);
        stock("1");
        receivable(CUSTOMER, "60", LocalDate.now().plusDays(30));
        Long orderId = order(CUSTOMER, "60", "1");

        // 校验三连
        assertThrows(BusinessException.class, () -> releaseService.create(req(orderId,
                LocalDate.now().plusDays(31), "有效期太长了不允许")));
        assertThrows(BusinessException.class, () -> releaseService.create(req(orderId, null, "短")));
        assertThrows(BusinessException.class, () -> releaseService.create(req(99999999L, null, "订单不存在的情况")));

        SalesCreditRelease draft = releaseService.create(req(orderId, null, "客户是老客户，先发货"));
        releaseService.delete(draft.getId());
        assertNull(releaseService.page(1, 20, null, null).getRecords().stream()
                .filter(r -> r.getId().equals(draft.getId())).findFirst().orElse(null), "草稿删除成功");

        SalesCreditRelease submitted = releaseService.create(req(orderId, null, "再来一张正式的申请单"));
        releaseService.submit(submitted.getId());
        BusinessException e = assertThrows(BusinessException.class,
                () -> releaseService.delete(submitted.getId()));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("撤销"), e.getMessage());

        Map<String, Object> active = releaseService.activeOfOrder(orderId);
        assertEquals(false, active.get("active"), "在审的放行单不算生效");
    }

    // ---------------- 造数 ----------------

    private CreditReleaseSaveRequest req(Long orderId, LocalDate validUntil, String reason) {
        CreditReleaseSaveRequest req = new CreditReleaseSaveRequest();
        req.setOrderId(orderId);
        req.setValidUntil(validUntil);
        req.setReason(reason);
        return req;
    }

    private void customer(Long id, String code, String name, String limit, int overdueDays) {
        BaseCustomer c = new BaseCustomer();
        c.setId(id);
        c.setCode(code);
        c.setName(name);
        c.setStatus("ENABLED");
        c.setDeleted(false);
        c.setCreditLimit(new BigDecimal(limit));
        c.setCreditCheck("BLOCK");
        c.setCreditOverdueDays(overdueDays);
        c.setCreditDays(30);
        customerMapper.insert(c);
    }

    private void stock(String qty) {
        jdbc.update("DELETE FROM inv_stock WHERE material_id = ?", MATERIAL);
        jdbc.update("DELETE FROM inv_transaction WHERE material_id = ?", MATERIAL);
        inventoryService.increase(MATERIAL, WAREHOUSE, new BigDecimal(qty), new BigDecimal("1"),
                "PUR_IN", "M103-TEST", 1L, "M103-INIT");
    }

    private Long order(Long customerId, String qty, String price) {
        SalesOrderRequest req = new SalesOrderRequest();
        req.setCustomerId(customerId);
        req.setOrderDate(LocalDate.now());
        SalesOrderRequest.Item item = new SalesOrderRequest.Item();
        item.setMaterialId(MATERIAL);
        item.setQuantity(new BigDecimal(qty));
        item.setPrice(new BigDecimal(price));
        req.setItems(List.of(item));
        return orderService.create(req).getId();
    }

    private Long delivery(Long orderId, Long orderItemId, String qty) {
        DeliveryRequest req = new DeliveryRequest();
        req.setOrderId(orderId);
        req.setWarehouseId(WAREHOUSE);
        req.setDeliveryDate(LocalDate.now());
        DeliveryRequest.Item line = new DeliveryRequest.Item();
        line.setOrderItemId(orderItemId);
        line.setQuantity(new BigDecimal(qty));
        req.setItems(List.of(line));
        return deliveryService.create(req).getId();
    }

    private void receivable(Long customerId, String amount, LocalDate dueDate) {
        ArapCreateRequest req = new ArapCreateRequest();
        req.setPartnerId(customerId);
        req.setBizType("M103-TEST");
        req.setBizId(customerId * 10 + seq);
        req.setBizNo("M103-AR-" + seq);
        req.setAmount(new BigDecimal(amount));
        req.setDueDate(dueDate);
        arapService.ensureReceivable(req);
        seq++;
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

    private void assertDecimal(String want, BigDecimal actual) {
        assertDecimal(want, actual, "");
    }

    private void assertDecimal(String want, BigDecimal actual, String message) {
        assertNotNull(actual, message + "：取不到值");
        assertEquals(0, new BigDecimal(want).compareTo(actual),
                message + "（期望 " + want + "，实际 " + actual.toPlainString() + "）");
    }

    private void as(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId, null,
                        List.of(new SimpleGrantedAuthority("sales:credit-release"),
                                new SimpleGrantedAuthority("sales:credit-release:manage"),
                                new SimpleGrantedAuthority("sales:credit-release:audit"),
                                new SimpleGrantedAuthority("sales:order"),
                                new SimpleGrantedAuthority("sales:delivery"))));
    }

    private void seedBaseData() {
        if (materialMapper.selectById(MATERIAL) == null) {
            BaseMaterial material = new BaseMaterial();
            material.setId(MATERIAL);
            material.setCode("M103-MAT");
            material.setName("信用放行测试物料");
            material.setUnit("PCS");
            material.setStatus("ENABLED");
            material.setDeleted(false);
            materialMapper.insert(material);
        }
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse warehouse = new BaseWarehouse();
            warehouse.setId(WAREHOUSE);
            warehouse.setCode("M103-WH");
            warehouse.setName("信用放行测试仓");
            warehouse.setStatus("ENABLED");
            warehouse.setDeleted(false);
            warehouseMapper.insert(warehouse);
        }
    }
}
