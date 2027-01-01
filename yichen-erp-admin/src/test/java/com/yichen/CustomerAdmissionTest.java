package com.yichen;

import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.base.service.CustomerService;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.service.InventoryService;
import com.yichen.sales.dto.CreditReleaseSaveRequest;
import com.yichen.sales.dto.DeliveryRequest;
import com.yichen.sales.dto.QuotationRequest;
import com.yichen.sales.dto.SalesOrderRequest;
import com.yichen.sales.dto.SalesPriceAgreementRequest;
import com.yichen.sales.dto.SalesReturnCreateRequest;
import com.yichen.sales.entity.SalesDelivery;
import com.yichen.sales.entity.SalesOrder;
import com.yichen.sales.entity.SalesOrderItem;
import com.yichen.sales.mapper.SalesOrderItemMapper;
import com.yichen.sales.service.SalesDeliveryService;
import com.yichen.sales.service.CreditReleaseService;
import com.yichen.sales.service.SalesOrderService;
import com.yichen.sales.service.SalesPriceAgreementService;
import com.yichen.sales.service.SalesQuotationService;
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
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M139 客户准入门禁（见 docs/customer-admission-design.md）。
 *
 * <p>被锁死的口径：
 * <ul>
 *   <li>① 两层准入：{@code status=DISABLED} → 30009；{@code blocked=true} → 30010，文案必须能区分；</li>
 *   <li>② 拦截点 = 建单（订单 / 报价单 / 客户价格协议）<b>+ 出库审核（真发货）</b>——
 *       这是与 M138 供应商准入的关键差别：暂停发货的意义就是拦住履约中的出货；</li>
 *   <li>③ 放行：订单 submit/approve、销售退货（D3）；</li>
 *   <li>④ 暂停必须填原因；恢复必须把 blocked/reason/at/by 四列全部清成 null（坑 61）；</li>
 *   <li>⑤ status 与 blocked 正交；编辑档案改不动这两列（坑 251 的后门）；</li>
 *   <li>⑥ 客户查不到仍是 10001；准入闸排在信用闸之前（D7 解耦）。</li>
 * </ul>
 */
class CustomerAdmissionTest extends PostgresIntegrationTest {

    private static final Long CUSTOMER = 886701L;
    private static final Long MATERIAL = 886702L;
    private static final Long WAREHOUSE = 886703L;
    private static final String CUSTOMER_CODE = "CA-C1";
    private static final String BLOCK_REASON = "欠款催收中，暂停发货";

    @Autowired private CustomerService customerService;
    @Autowired private SalesOrderService orderService;
    @Autowired private SalesQuotationService quotationService;
    @Autowired private SalesPriceAgreementService agreementService;
    @Autowired private SalesDeliveryService deliveryService;
    @Autowired private SalesReturnService returnService;
    @Autowired private CreditReleaseService releaseService;

    @Autowired private BaseCustomerMapper customerMapper;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;
    @Autowired private SalesOrderItemMapper orderItemMapper;
    @Autowired private InventoryService inventoryService;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        as();
        seed();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    // ---------------- ① 两层准入 ----------------

    @Test
    @DisplayName("暂停发货不填原因 → 10001；空白串与超 200 字同样拒，且不落库")
    void blockRequiresReason() {
        BusinessException blank = assertThrows(BusinessException.class, () -> customerService.block(CUSTOMER, null));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), blank.getCode());
        assertTrue(blank.getMessage().contains("必须填写原因"), blank.getMessage());

        BusinessException spaces = assertThrows(BusinessException.class, () -> customerService.block(CUSTOMER, "   "));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), spaces.getCode(), "空白串等于没填");

        BusinessException tooLong = assertThrows(BusinessException.class,
                () -> customerService.block(CUSTOMER, "长".repeat(201)));
        assertTrue(tooLong.getMessage().contains("200"), tooLong.getMessage());

        assertFalse(blockedFlag(), "校验失败不能落库");
    }

    @Test
    @DisplayName("暂停后建销售订单 → 30010，文案含客户编码与原因")
    void blockedCustomerCannotCreateOrder() {
        customerService.block(CUSTOMER, BLOCK_REASON);

        BusinessException e = assertThrows(BusinessException.class, () -> orderService.create(orderReq(CUSTOMER)));
        assertEquals(ErrorCode.CUSTOMER_DELIVERY_BLOCKED.getCode(), e.getCode());
        assertTrue(e.getMessage().contains(CUSTOMER_CODE), "要点名是哪个客户: " + e.getMessage());
        assertTrue(e.getMessage().contains(BLOCK_REASON), "要把原因带出来: " + e.getMessage());
        assertEquals(0, orderCount(), "被拒的订单不能落库");
    }

    @Test
    @DisplayName("停用后建销售订单 → 30009（与 30010 码与文案都不同）；启用后恢复可下单")
    void disabledCustomerCannotCreateOrder() {
        customerService.disable(CUSTOMER);

        BusinessException e = assertThrows(BusinessException.class, () -> orderService.create(orderReq(CUSTOMER)));
        assertEquals(ErrorCode.CUSTOMER_DISABLED.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("已停用"), e.getMessage());
        assertFalse(e.getMessage().contains("暂停发货"), "两层准入的文案不能混: " + e.getMessage());

        customerService.enable(CUSTOMER);
        assertEquals("ENABLED", customerMapper.selectById(CUSTOMER).getStatus());
        assertNotNull(orderService.create(orderReq(CUSTOMER)).getId(), "启用后应能下单");
    }

    // ---------------- ④ 恢复要真清空 ----------------

    @Test
    @DisplayName("恢复发货：blocked/reason/at/by 四列全部清成 null（坑 61 的验证点），之后可下单")
    void unblockClearsBlockFields() {
        customerService.block(CUSTOMER, BLOCK_REASON);
        Map<String, Object> blocked = jdbc.queryForMap(
                "SELECT blocked, block_reason, blocked_at, blocked_by FROM base_customer WHERE id = ?", CUSTOMER);
        assertEquals(Boolean.TRUE, blocked.get("blocked"));
        assertEquals(BLOCK_REASON, blocked.get("block_reason"));
        assertNotNull(blocked.get("blocked_at"), "暂停时间要留痕");
        assertEquals(1L, ((Number) blocked.get("blocked_by")).longValue(), "操作人取安全上下文 userId");

        customerService.unblock(CUSTOMER);

        Map<String, Object> after = jdbc.queryForMap(
                "SELECT blocked, block_reason, blocked_at, blocked_by FROM base_customer WHERE id = ?", CUSTOMER);
        assertEquals(Boolean.FALSE, after.get("blocked"));
        assertNull(after.get("block_reason"), "原因必须清空，不能留上一轮的值");
        assertNull(after.get("blocked_at"), "暂停时间必须清空");
        assertNull(after.get("blocked_by"), "操作人必须清空");
        assertNotNull(orderService.create(orderReq(CUSTOMER)).getId(), "恢复后应能下单");
    }

    @Test
    @DisplayName("重复暂停：同原因幂等；换原因覆盖并刷新，始终只有一行")
    void blockRepeatedOverwritesReason() {
        customerService.block(CUSTOMER, "第一个原因");
        customerService.block(CUSTOMER, "第一个原因");
        assertEquals("第一个原因", reasonOf());

        customerService.block(CUSTOMER, BLOCK_REASON);
        assertEquals(BLOCK_REASON, reasonOf(), "换原因要覆盖");
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM base_customer WHERE id = ?", Integer.class, CUSTOMER));
        BusinessException e = assertThrows(BusinessException.class, () -> orderService.create(orderReq(CUSTOMER)));
        assertTrue(e.getMessage().contains(BLOCK_REASON), "报错要带最新原因: " + e.getMessage());
    }

    // ---------------- ② 四个入口全覆盖 ----------------

    @Test
    @DisplayName("暂停后建销售报价单 → 30010（询价入口也拦）")
    void blockedCustomerCannotCreateQuotation() {
        customerService.block(CUSTOMER, BLOCK_REASON);

        BusinessException e = assertThrows(BusinessException.class, () -> quotationService.create(quotationReq()));
        assertEquals(ErrorCode.CUSTOMER_DELIVERY_BLOCKED.getCode(), e.getCode());
        assertTrue(e.getMessage().contains(CUSTOMER_CODE), e.getMessage());
    }

    @Test
    @DisplayName("暂停后建客户价格协议 → 30010（不再给暂停客户谈新价）")
    void blockedCustomerCannotCreatePriceAgreement() {
        customerService.block(CUSTOMER, BLOCK_REASON);

        BusinessException e = assertThrows(BusinessException.class, () -> agreementService.create(agreementReq()));
        assertEquals(ErrorCode.CUSTOMER_DELIVERY_BLOCKED.getCode(), e.getCode());
        assertTrue(e.getMessage().contains(CUSTOMER_CODE), e.getMessage());
    }

    @Test
    @DisplayName("暂停前已建的出库单，暂停后审核 → 30010，且库存未动、订单行已发数量未变、单据仍 DRAFT")
    void blockedCustomerCannotShipDelivery() {
        SalesOrder order = approvedOrder("3");
        SalesDelivery delivery = newDelivery(order, "3");
        BigDecimal stockBefore = inventoryService.getStock(MATERIAL, WAREHOUSE).getQuantity();
        BigDecimal deliveredBefore = firstItem(order.getId()).getDeliveredQty();

        customerService.block(CUSTOMER, BLOCK_REASON);

        BusinessException e = assertThrows(BusinessException.class, () -> deliveryService.approve(delivery.getId()));
        assertEquals(ErrorCode.CUSTOMER_DELIVERY_BLOCKED.getCode(), e.getCode());
        assertTrue(e.getMessage().contains(BLOCK_REASON), e.getMessage());

        assertEquals(0, stockBefore.compareTo(inventoryService.getStock(MATERIAL, WAREHOUSE).getQuantity()),
                "闸必须在扣库存之前——拒单时库存必须一分不动");
        assertEquals(0, deliveredBefore.compareTo(firstItem(order.getId()).getDeliveredQty()),
                "被拒的出库单不能把订单行已发数量改掉");
        assertEquals("DRAFT", jdbc.queryForObject(
                "SELECT status FROM sales_delivery WHERE id = ?", String.class, delivery.getId()),
                "被拒后单据仍停在 DRAFT，恢复发货后还能再审一次");
    }


    @Test
    @DisplayName("信用放行单不能解发货闸（D7）：放行单生效后暂停，出库审核仍 30010")
    void creditReleaseCannotBypassDeliveryBlock() {
        // 额度 100、单笔 300 → 必超额；放行单是金额闸唯一豁免，资质闸不该被它豁免
        jdbc.update("UPDATE base_customer SET credit_limit = 100, credit_check = 'BLOCK' WHERE id = ?", CUSTOMER);
        SalesOrderRequest big = orderReq(CUSTOMER);
        big.getItems().get(0).setQuantity(new BigDecimal("3"));
        big.getItems().get(0).setPrice(new BigDecimal("100"));
        SalesOrder order = orderService.create(big);

        CreditReleaseSaveRequest req = new CreditReleaseSaveRequest();
        req.setOrderId(order.getId());
        req.setReason("老客户先发货，M139 D7 验证");
        var release = releaseService.create(req);
        releaseService.submit(release.getId());
        releaseService.approve(release.getId());
        assertTrue(releaseService.detail(release.getId()).getEffective(), "放行单必须处于生效态");

        orderService.submit(order.getId());
        orderService.approve(order.getId());
        SalesDelivery delivery = newDelivery(orderService.detail(order.getId()).getOrder(), "3");

        customerService.block(CUSTOMER, BLOCK_REASON);

        BusinessException e = assertThrows(BusinessException.class, () -> deliveryService.approve(delivery.getId()));
        assertEquals(ErrorCode.CUSTOMER_DELIVERY_BLOCKED.getCode(), e.getCode(),
                "放行单只解金额闸，不能把资质闸一起解掉");
    }

    @Test
    @DisplayName("停用后审核出库 → 30009（发货闸也要分两层，不能只查暂停标记）")
    void disabledCustomerCannotShipDelivery() {
        SalesOrder order = approvedOrder("3");
        SalesDelivery delivery = newDelivery(order, "3");
        BigDecimal stockBefore = inventoryService.getStock(MATERIAL, WAREHOUSE).getQuantity();

        customerService.disable(CUSTOMER);

        BusinessException e = assertThrows(BusinessException.class, () -> deliveryService.approve(delivery.getId()));
        assertEquals(ErrorCode.CUSTOMER_DISABLED.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("已停用"), e.getMessage());
        assertEquals(0, stockBefore.compareTo(inventoryService.getStock(MATERIAL, WAREHOUSE).getQuantity()),
                "停用被拒时库存同样不能动");
    }

    // ---------------- ⑤ 正交 / ⑥ 闸位与查不到 ----------------

    @Test
    @DisplayName("停用与暂停互不覆盖：同时命中先报 30009；只启用不解除暂停（仍 30010）")
    void disableAndBlockAreOrthogonal() {
        customerService.block(CUSTOMER, BLOCK_REASON);
        customerService.disable(CUSTOMER);
        assertTrue(blockedFlag(), "停用不能顺手把暂停标记清掉");
        assertEquals("DISABLED", customerMapper.selectById(CUSTOMER).getStatus());

        BusinessException disabled = assertThrows(BusinessException.class,
                () -> orderService.create(orderReq(CUSTOMER)));
        assertEquals(ErrorCode.CUSTOMER_DISABLED.getCode(), disabled.getCode(), "两层同时命中时先报停用");

        customerService.enable(CUSTOMER);
        BusinessException blocked = assertThrows(BusinessException.class,
                () -> orderService.create(orderReq(CUSTOMER)));
        assertEquals(ErrorCode.CUSTOMER_DELIVERY_BLOCKED.getCode(), blocked.getCode(), "启用不解除暂停");

        customerService.unblock(CUSTOMER);
        assertNotNull(orderService.create(orderReq(CUSTOMER)).getId());
    }

    @Test
    @DisplayName("准入闸排在信用闸之前：额度也超限时先报 30010，不是 30005（D7 解耦）")
    void admissionGateRunsBeforeCreditGate() {
        // 额度 1 元、超额动作 BLOCK：一单 10 × 100 = 1000 本来必撞 30005
        jdbc.update("UPDATE base_customer SET credit_limit = 1, credit_check = 'BLOCK' WHERE id = ?", CUSTOMER);
        customerService.block(CUSTOMER, BLOCK_REASON);

        BusinessException e = assertThrows(BusinessException.class, () -> orderService.create(orderReq(CUSTOMER)));
        assertEquals(ErrorCode.CUSTOMER_DELIVERY_BLOCKED.getCode(), e.getCode(),
                "资质闸先于金额闸：否则用户会去申请额度放行，而问题根本不在额度");
        assertNotEquals(ErrorCode.CREDIT_LIMIT_EXCEEDED.getCode(), e.getCode());
    }

    @Test
    @DisplayName("客户 id 查不到仍是 10001（外键脏数据，不套用「查不到就放行」）")
    void unknownCustomerRejected() {
        BusinessException e = assertThrows(BusinessException.class, () -> orderService.create(orderReq(999999L)));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("客户不存在"), e.getMessage());
    }

    @Test
    @DisplayName("停用后建单据被拒，但既有订单的 submit/approve 不受影响（D3 放行）")
    void orderSubmitAndApproveAllowedAfterBlock() {
        SalesOrder order = orderService.create(orderReq(CUSTOMER));
        customerService.block(CUSTOMER, BLOCK_REASON);

        orderService.submit(order.getId());
        orderService.approve(order.getId());
        assertEquals("APPROVED", jdbc.queryForObject(
                "SELECT status FROM sales_order WHERE id = ?", String.class, order.getId()),
                "暂停发货不该拦住订单审批（审批不是发货）");
    }

    @Test
    @DisplayName("暂停后销售退货仍可做（售后闭环不能被资质冻结堵死）")
    void returnAllowedAfterBlock() {
        SalesOrder order = approvedOrder("4");
        SalesDelivery delivery = newDelivery(order, "4");
        deliveryService.approve(delivery.getId());
        Long deliveryItemId = jdbc.queryForObject(
                "SELECT id FROM sales_delivery_item WHERE delivery_id = ? AND deleted = FALSE ORDER BY id LIMIT 1",
                Long.class, delivery.getId());

        customerService.block(CUSTOMER, BLOCK_REASON);

        SalesReturnCreateRequest req = new SalesReturnCreateRequest();
        req.setDeliveryId(delivery.getId());
        req.setReturnDate(LocalDate.now());
        req.setReturnReason("QUALITY");
        SalesReturnCreateRequest.Item item = new SalesReturnCreateRequest.Item();
        item.setDeliveryItemId(deliveryItemId);
        item.setQuantity(new BigDecimal("1"));
        req.setItems(List.of(item));

        assertNotNull(returnService.create(req).getId(), "暂停后仍必须能退货");
    }

    @Test
    @DisplayName("编辑档案（PUT 整行回填）改不动 status/blocked：准入只能走专用端点（坑 251 的后门）")
    void updateNeverTouchesAdmissionColumns() {
        customerService.disable(CUSTOMER);
        customerService.block(CUSTOMER, BLOCK_REASON);

        BaseCustomer edit = new BaseCustomer();
        edit.setCode("CA-C1-CHANGED");
        edit.setName("改名后的客户");
        edit.setStatus("ENABLED");
        edit.setBlocked(false);
        edit.setBlockReason(null);
        customerService.update(CUSTOMER, edit);

        BaseCustomer after = customerMapper.selectById(CUSTOMER);
        assertEquals("DISABLED", after.getStatus(), "编辑档案不能把停用改回启用");
        assertTrue(Boolean.TRUE.equals(after.getBlocked()), "编辑档案不能解除暂停");
        assertEquals(BLOCK_REASON, after.getBlockReason(), "原因不能被整行回填清掉");
        assertEquals(CUSTOMER_CODE, after.getCode(), "编码本来就不许改");
        assertEquals("改名后的客户", after.getName(), "常规字段照常生效");
    }

    @Test
    @DisplayName("权限种子 base:customer:delivery 已落库并授给 ADMIN（坑 48：写死 id 会静默 0 行）")
    void permissionSeeded() {
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM sys_permission WHERE code = 'base:customer:delivery' AND deleted = FALSE",
                Integer.class));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM sys_role_permission rp "
                        + "JOIN sys_permission p ON p.id = rp.permission_id "
                        + "WHERE p.code = 'base:customer:delivery' AND rp.role_id = 1", Integer.class),
                "ADMIN 必须被授权，否则页面上没人能点暂停发货");
    }

    // ---------------- 造数与读取 ----------------

    private void seed() {
        if (customerMapper.selectById(CUSTOMER) == null) {
            BaseCustomer customer = new BaseCustomer();
            customer.setId(CUSTOMER);
            customer.setCode(CUSTOMER_CODE);
            customer.setName("准入测试客户");
            customer.setStatus("ENABLED");
            customer.setDeleted(false);
            customer.setCreditDays(30);
            customer.setBlocked(false);
            customerMapper.insert(customer);
        }
        if (materialMapper.selectById(MATERIAL) == null) {
            BaseMaterial material = new BaseMaterial();
            material.setId(MATERIAL);
            material.setCode("CA-M1");
            material.setName("准入测试物料");
            material.setSpec("SPEC");
            material.setUnit("PCS");
            material.setStatus("ENABLED");
            material.setDeleted(false);
            material.setSalePrice(new BigDecimal("100"));
            material.setSafetyStock(BigDecimal.ZERO);
            material.setMinOrderQty(BigDecimal.ZERO);
            material.setOrderMultiple(BigDecimal.ZERO);
            material.setMinProductionQty(BigDecimal.ZERO);
            material.setProductionRounding(BigDecimal.ZERO);
            materialMapper.insert(material);
        }
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse w = new BaseWarehouse();
            w.setId(WAREHOUSE);
            w.setCode("CA-WH1");
            w.setName("准入测试仓");
            w.setStatus("ENABLED");
            w.setDeleted(false);
            warehouseMapper.insert(w);
        }
        cleanBusinessDocs();
        // 出库要扣库存：成本 50，够发 100 件
        inventoryService.increase(MATERIAL, WAREHOUSE, new BigDecimal("100"), new BigDecimal("50"),
                "PUR_IN", "CA-SEED", 1L, "CA-SEED-INIT");
    }

    private void cleanBusinessDocs() {
        jdbc.update("DELETE FROM sales_delivery_item WHERE delivery_id IN "
                + "(SELECT id FROM sales_delivery WHERE customer_id = ?)", CUSTOMER);
        jdbc.update("DELETE FROM sales_delivery WHERE customer_id = ?", CUSTOMER);
        jdbc.update("DELETE FROM sales_order_item WHERE order_id IN "
                + "(SELECT id FROM sales_order WHERE customer_id = ?)", CUSTOMER);
        jdbc.update("DELETE FROM sales_order WHERE customer_id = ?", CUSTOMER);
        jdbc.update("DELETE FROM inv_transaction WHERE material_id = ?", MATERIAL);
        jdbc.update("DELETE FROM inv_stock WHERE material_id = ?", MATERIAL);
    }

    private void as() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(1L, null, List.of(
                        new SimpleGrantedAuthority("sales:order"),
                        new SimpleGrantedAuthority("sales:delivery"),
                        new SimpleGrantedAuthority("sales:return"),
                        new SimpleGrantedAuthority("sales:quotation"),
                        new SimpleGrantedAuthority("sales:price"),
                        new SimpleGrantedAuthority("base:customer:delivery"),
                        new SimpleGrantedAuthority("biz:base"),
                        new SimpleGrantedAuthority("biz:sales"))));
    }

    private SalesOrderRequest orderReq(Long customerId) {
        SalesOrderRequest req = new SalesOrderRequest();
        req.setCustomerId(customerId);
        req.setOrderDate(LocalDate.now());
        SalesOrderRequest.Item item = new SalesOrderRequest.Item();
        item.setMaterialId(MATERIAL);
        item.setQuantity(new BigDecimal("3"));
        item.setPrice(new BigDecimal("100"));
        req.setItems(List.of(item));
        return req;
    }

    private SalesOrder approvedOrder(String qty) {
        SalesOrderRequest req = orderReq(CUSTOMER);
        req.getItems().get(0).setQuantity(new BigDecimal(qty));
        SalesOrder order = orderService.create(req);
        orderService.submit(order.getId());
        orderService.approve(order.getId());
        return orderService.detail(order.getId()).getOrder();
    }

    private SalesOrderItem firstItem(Long orderId) {
        return orderItemMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<SalesOrderItem>()
                        .eq(SalesOrderItem::getOrderId, orderId)).get(0);
    }

    private SalesDelivery newDelivery(SalesOrder order, String qty) {
        DeliveryRequest req = new DeliveryRequest();
        req.setOrderId(order.getId());
        req.setWarehouseId(WAREHOUSE);
        req.setDeliveryDate(LocalDate.now());
        DeliveryRequest.Item item = new DeliveryRequest.Item();
        item.setOrderItemId(firstItem(order.getId()).getId());
        item.setQuantity(new BigDecimal(qty));
        req.setItems(List.of(item));
        return deliveryService.create(req);
    }

    private QuotationRequest quotationReq() {
        QuotationRequest req = new QuotationRequest();
        req.setCustomerId(CUSTOMER);
        req.setQuotationDate(LocalDate.now());
        QuotationRequest.Item item = new QuotationRequest.Item();
        item.setMaterialId(MATERIAL);
        item.setQuantity(new BigDecimal("5"));
        item.setPrice(new BigDecimal("100"));
        item.setDiscountRate(BigDecimal.ZERO);
        req.setItems(List.of(item));
        return req;
    }

    private SalesPriceAgreementRequest agreementReq() {
        SalesPriceAgreementRequest req = new SalesPriceAgreementRequest();
        req.setCustomerId(CUSTOMER);
        req.setMaterialId(MATERIAL);
        req.setMinQty(new BigDecimal("1"));
        req.setPrice(new BigDecimal("95"));
        req.setValidFrom(LocalDate.now());
        return req;
    }

    private boolean blockedFlag() {
        return Boolean.TRUE.equals(
                jdbc.queryForObject("SELECT blocked FROM base_customer WHERE id = ?", Boolean.class, CUSTOMER));
    }

    private String reasonOf() {
        return jdbc.queryForObject("SELECT block_reason FROM base_customer WHERE id = ?", String.class, CUSTOMER);
    }

    private Integer orderCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM sales_order", Integer.class);
    }
}
