package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.base.service.SupplierService;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.framework.config.TenantContext;
import com.yichen.purchase.dto.PurchaseOrderRequest;
import com.yichen.purchase.dto.PurchasePriceAgreementRequest;
import com.yichen.purchase.dto.PurchaseQuotationRequest;
import com.yichen.purchase.dto.PurchaseRequisitionRequest;
import com.yichen.purchase.dto.ReceiveRequest;
import com.yichen.purchase.dto.ReturnCreateRequest;
import com.yichen.purchase.dto.SubcontractSaveRequest;
import com.yichen.purchase.entity.PurchaseOrder;
import com.yichen.purchase.entity.PurchaseReceive;
import com.yichen.purchase.entity.PurchaseRequisition;
import com.yichen.purchase.service.PurchaseOrderService;
import com.yichen.purchase.service.PurchasePriceAgreementService;
import com.yichen.purchase.service.PurchaseQuotationService;
import com.yichen.purchase.service.PurchaseReceiveService;
import com.yichen.purchase.service.PurchaseRequisitionService;
import com.yichen.purchase.service.PurchaseReturnService;
import com.yichen.purchase.service.SubcontractService;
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
 * M138 供应商准入门禁（见 docs/supplier-admission-design.md）。
 *
 * <p>被锁死的口径：
 * <ul>
 *   <li>① 两层准入：{@code status=DISABLED} → 30007；{@code blocked=true} → 30008，文案必须能区分；</li>
 *   <li>② 拦截点 = 采购单据「保存」：采购订单 / 请购转单 / 报价单 / 价格协议 / 委外单五类共六个入口；</li>
 *   <li>③ 放行：已批准订单的收货、既有入库的退货（D3 存量履行不拦）；</li>
 *   <li>④ 暂停必须填原因；恢复必须把 blocked/reason/at/by 四列全部清成 null（坑 61）；</li>
 *   <li>⑤ status 与 blocked 正交，互不覆盖；</li>
 *   <li>⑥ 供应商查不到仍是 10001（不套用「查不到就放行」的坑 65）。</li>
 * </ul>
 */
class SupplierAdmissionTest extends PostgresIntegrationTest {

    private static final Long SUPPLIER = 885701L;
    private static final Long MATERIAL = 885702L;
    private static final Long WAREHOUSE = 885703L;
    private static final String SUPPLIER_CODE = "SA-S1";
    private static final String BLOCK_REASON = "来料不合格待整改";

    @Autowired private SupplierService supplierService;
    @Autowired private PurchaseOrderService orderService;
    @Autowired private PurchaseReceiveService receiveService;
    @Autowired private PurchaseReturnService returnService;
    @Autowired private PurchaseQuotationService quotationService;
    @Autowired private PurchasePriceAgreementService agreementService;
    @Autowired private SubcontractService subcontractService;
    @Autowired private PurchaseRequisitionService requisitionService;

    @Autowired private BaseSupplierMapper supplierMapper;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;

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
    @DisplayName("暂停采购不填原因 → 10001；超过 200 字同样拒（原因要能解释给下一个人看）")
    void blockRequiresReason() {
        BusinessException blank = assertThrows(BusinessException.class, () -> supplierService.block(SUPPLIER, null));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), blank.getCode());
        assertTrue(blank.getMessage().contains("必须填写原因"), blank.getMessage());

        BusinessException spaces = assertThrows(BusinessException.class, () -> supplierService.block(SUPPLIER, "   "));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), spaces.getCode(), "空白串等于没填");

        BusinessException tooLong = assertThrows(BusinessException.class,
                () -> supplierService.block(SUPPLIER, "长".repeat(201)));
        assertTrue(tooLong.getMessage().contains("200"), tooLong.getMessage());

        assertFalse(blockedFlag(), "校验失败不能落库");
    }

    @Test
    @DisplayName("暂停后建采购订单 → 30008，文案含供应商编码与原因")
    void blockedSupplierCannotCreateOrder() {
        supplierService.block(SUPPLIER, BLOCK_REASON);

        BusinessException e = assertThrows(BusinessException.class, () -> orderService.create(orderReq(SUPPLIER)));
        assertEquals(ErrorCode.SUPPLIER_BLOCKED.getCode(), e.getCode());
        assertTrue(e.getMessage().contains(SUPPLIER_CODE), "要点名是哪家供应商: " + e.getMessage());
        assertTrue(e.getMessage().contains(BLOCK_REASON), "要把原因带出来: " + e.getMessage());
        assertEquals(0, orderCount(), "被拒的订单不能落库");
    }

    @Test
    @DisplayName("停用后建采购订单 → 30007（与 30008 文案、码都不同）；启用后恢复可下单")
    void disabledSupplierCannotCreateOrder() {
        supplierService.disable(SUPPLIER);

        BusinessException e = assertThrows(BusinessException.class, () -> orderService.create(orderReq(SUPPLIER)));
        assertEquals(ErrorCode.SUPPLIER_DISABLED.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("已停用"), e.getMessage());
        assertFalse(e.getMessage().contains("暂停采购"), "两层准入的文案不能混: " + e.getMessage());

        supplierService.enable(SUPPLIER);
        assertEquals("ENABLED", supplierMapper.selectById(SUPPLIER).getStatus());
        assertNotNull(orderService.create(orderReq(SUPPLIER)).getId(), "启用后应能下单");
    }

    // ---------------- ④ 恢复要真清空 ----------------

    @Test
    @DisplayName("恢复采购：blocked/reason/at/by 四列全部清成 null（坑 61 的验证点），之后可下单")
    void unblockClearsBlockFields() {
        supplierService.block(SUPPLIER, BLOCK_REASON);
        Map<String, Object> blocked = jdbc.queryForMap(
                "SELECT blocked, block_reason, blocked_at, blocked_by FROM base_supplier WHERE id = ?", SUPPLIER);
        assertEquals(Boolean.TRUE, blocked.get("blocked"));
        assertEquals(BLOCK_REASON, blocked.get("block_reason"));
        assertNotNull(blocked.get("blocked_at"), "暂停时间要留痕");
        assertEquals(1L, ((Number) blocked.get("blocked_by")).longValue(), "操作人取安全上下文 userId");

        supplierService.unblock(SUPPLIER);

        Map<String, Object> after = jdbc.queryForMap(
                "SELECT blocked, block_reason, blocked_at, blocked_by FROM base_supplier WHERE id = ?", SUPPLIER);
        assertEquals(Boolean.FALSE, after.get("blocked"));
        assertNull(after.get("block_reason"), "原因必须清空，不能留上一轮的值");
        assertNull(after.get("blocked_at"), "暂停时间必须清空");
        assertNull(after.get("blocked_by"), "操作人必须清空");
        assertNotNull(orderService.create(orderReq(SUPPLIER)).getId(), "恢复后应能下单");
    }

    @Test
    @DisplayName("重复暂停：同原因幂等；换原因覆盖并刷新时间，始终只有一行、不留两条记录")
    void blockRepeatedOverwritesReason() {
        supplierService.block(SUPPLIER, "第一个原因");
        supplierService.block(SUPPLIER, "第一个原因");
        assertEquals("第一个原因", reasonOf());

        supplierService.block(SUPPLIER, BLOCK_REASON);
        assertEquals(BLOCK_REASON, reasonOf(), "换原因要覆盖");
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM base_supplier WHERE id = ?", Integer.class, SUPPLIER));
        BusinessException e = assertThrows(BusinessException.class, () -> orderService.create(orderReq(SUPPLIER)));
        assertTrue(e.getMessage().contains(BLOCK_REASON), "报错要带最新原因: " + e.getMessage());
    }

    // ---------------- ② 五个入口全覆盖 ----------------

    @Test
    @DisplayName("暂停后建报价单 → 30008（询价入口也拦，不只采购订单）")
    void blockedSupplierCannotCreateQuotation() {
        supplierService.block(SUPPLIER, BLOCK_REASON);

        BusinessException e = assertThrows(BusinessException.class, () -> quotationService.create(quotationReq()));
        assertEquals(ErrorCode.SUPPLIER_BLOCKED.getCode(), e.getCode());
        assertTrue(e.getMessage().contains(SUPPLIER_CODE), e.getMessage());
    }

    @Test
    @DisplayName("暂停后建价格协议 → 30008（不再给暂停供应商谈新价）")
    void blockedSupplierCannotCreatePriceAgreement() {
        supplierService.block(SUPPLIER, BLOCK_REASON);

        BusinessException e = assertThrows(BusinessException.class, () -> agreementService.create(agreementReq()));
        assertEquals(ErrorCode.SUPPLIER_BLOCKED.getCode(), e.getCode());
        assertTrue(e.getMessage().contains(SUPPLIER_CODE), e.getMessage());
    }

    @Test
    @DisplayName("暂停后建委外单 → 30008（开放接口建单走同一个入口）")
    void blockedSupplierCannotCreateSubcontract() {
        supplierService.block(SUPPLIER, BLOCK_REASON);

        BusinessException e = assertThrows(BusinessException.class, () -> subcontractService.create(subcontractReq()));
        assertEquals(ErrorCode.SUPPLIER_BLOCKED.getCode(), e.getCode());
        assertTrue(e.getMessage().contains(SUPPLIER_CODE), e.getMessage());
    }

    @Test
    @DisplayName("暂停后请购转采购订单 → 30008（转单是内部建单，绕不过保存校验，必须自己过准入）")
    void blockedSupplierCannotConvertRequisition() {
        PurchaseRequisition requisition = requisitionService.create(requisitionReq());
        requisitionService.submit(requisition.getId());
        requisitionService.approve(requisition.getId());

        supplierService.block(SUPPLIER, BLOCK_REASON);

        BusinessException e = assertThrows(BusinessException.class,
                () -> requisitionService.convert(requisition.getId(), SUPPLIER));
        assertEquals(ErrorCode.SUPPLIER_BLOCKED.getCode(), e.getCode());
        assertTrue(e.getMessage().contains(SUPPLIER_CODE), e.getMessage());
        assertEquals(0, orderCount(), "转单被拒不能留下半张订单");
        assertEquals("APPROVED", requisitionService.detail(requisition.getId()).getRequisition().getStatus(),
                "被拒后请购单仍停在 APPROVED，还能再转");
    }

    // ---------------- ③ 存量履行放行 ----------------

    @Test
    @DisplayName("暂停前已批准的订单：暂停后照常收货并过账（D3 存量履行不拦）")
    void approvedOrderStillReceivableAfterBlock() {
        PurchaseOrder order = approvedOrder();
        supplierService.block(SUPPLIER, BLOCK_REASON);

        PurchaseReceive receive = receiveService.create(receiveReq(order));
        assertNotNull(receive.getId(), "暂停不应阻断既有订单收货");
        receiveService.approve(receive.getId());
        assertEquals("APPROVED", jdbc.queryForObject(
                "SELECT status FROM purchase_receive WHERE id = ?", String.class, receive.getId()));
    }

    @Test
    @DisplayName("暂停后对既有入库退货照常（退货是既有收货的闭环，拦了就成了收不回去的烂账）")
    void returnAllowedAfterBlock() {
        PurchaseOrder order = approvedOrder();
        PurchaseReceive receive = receiveService.create(receiveReq(order));
        receiveService.approve(receive.getId());
        Long receiveItemId = jdbc.queryForObject(
                "SELECT id FROM purchase_receive_item WHERE receive_id = ? AND deleted = FALSE ORDER BY id LIMIT 1",
                Long.class, receive.getId());

        supplierService.block(SUPPLIER, BLOCK_REASON);

        ReturnCreateRequest req = new ReturnCreateRequest();
        req.setSupplierId(SUPPLIER);
        req.setWarehouseId(WAREHOUSE);
        req.setReturnDate(LocalDate.now());
        req.setReturnReason("QUALITY");
        ReturnCreateRequest.Item item = new ReturnCreateRequest.Item();
        item.setReceiveItemId(receiveItemId);
        item.setQuantity(new BigDecimal("2"));
        req.setItems(List.of(item));

        assertNotNull(returnService.create(req).getId(), "暂停后仍必须能退货");
    }

    // ---------------- ⑤ 两层正交 / ⑥ 查不到仍拒 ----------------

    @Test
    @DisplayName("停用与暂停互不覆盖：停用→启用后暂停仍在（仍 30008），恢复后才可下单")
    void disableAndBlockAreOrthogonal() {
        supplierService.block(SUPPLIER, BLOCK_REASON);
        supplierService.disable(SUPPLIER);
        assertTrue(blockedFlag(), "停用不能顺手把暂停标记清掉");
        assertEquals("DISABLED", supplierMapper.selectById(SUPPLIER).getStatus());

        BusinessException disabled = assertThrows(BusinessException.class, () -> orderService.create(orderReq(SUPPLIER)));
        assertEquals(ErrorCode.SUPPLIER_DISABLED.getCode(), disabled.getCode(), "两层同时命中时先报停用");

        supplierService.enable(SUPPLIER);
        BusinessException blocked = assertThrows(BusinessException.class, () -> orderService.create(orderReq(SUPPLIER)));
        assertEquals(ErrorCode.SUPPLIER_BLOCKED.getCode(), blocked.getCode(), "启用不解除暂停");

        supplierService.unblock(SUPPLIER);
        assertNotNull(orderService.create(orderReq(SUPPLIER)).getId());
    }

    @Test
    @DisplayName("供应商 id 查不到仍是 10001（外键脏数据，不套用「查不到就放行」）")
    void unknownSupplierRejected() {
        BusinessException e = assertThrows(BusinessException.class, () -> orderService.create(orderReq(999999L)));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("供应商不存在"), e.getMessage());
    }

    @Test
    @DisplayName("权限种子 base:supplier:status 已落库并授给 ADMIN（坑 48：写死 id 会静默 0 行）")
    void permissionSeeded() {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM sys_permission WHERE code = 'base:supplier:status' AND deleted = FALSE",
                Integer.class);
        assertEquals(1, count);
        Integer granted = jdbc.queryForObject(
                "SELECT COUNT(*) FROM sys_role_permission rp "
                        + "JOIN sys_permission p ON p.id = rp.permission_id "
                        + "WHERE p.code = 'base:supplier:status' AND rp.role_id = 1", Integer.class);
        assertEquals(1, granted, "ADMIN 必须被授权，否则页面上没人能点暂停");
    }

    // ---------------- 造数与读取 ----------------

    private void seed() {
        if (supplierMapper.selectById(SUPPLIER) == null) {
            BaseSupplier s = new BaseSupplier();
            s.setId(SUPPLIER);
            s.setCode(SUPPLIER_CODE);
            s.setName("准入测试供应商");
            s.setStatus("ENABLED");
            s.setCreditDays(30);
            s.setBlocked(false);
            s.setDeleted(false);
            supplierMapper.insert(s);
        }
        if (materialMapper.selectById(MATERIAL) == null) {
            BaseMaterial m = new BaseMaterial();
            m.setId(MATERIAL);
            m.setCode("SA-M1");
            m.setName("准入测试物料");
            m.setSpec("SPEC");
            m.setUnit("PCS");
            m.setStatus("ENABLED");
            m.setDeleted(false);
            m.setPurchasePrice(new BigDecimal("10"));
            m.setSafetyStock(BigDecimal.ZERO);
            m.setMinOrderQty(BigDecimal.ZERO);
            m.setOrderMultiple(BigDecimal.ZERO);
            m.setMinProductionQty(BigDecimal.ZERO);
            m.setProductionRounding(BigDecimal.ZERO);
            materialMapper.insert(m);
        }
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse w = new BaseWarehouse();
            w.setId(WAREHOUSE);
            w.setCode("SA-WH1");
            w.setName("准入测试仓");
            w.setStatus("ENABLED");
            w.setDeleted(false);
            warehouseMapper.insert(w);
        }
    }

    private void as() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(1L, null, List.of(
                        new SimpleGrantedAuthority("purchase:order"),
                        new SimpleGrantedAuthority("purchase:receive"),
                        new SimpleGrantedAuthority("purchase:return"),
                        new SimpleGrantedAuthority("purchase:quotation"),
                        new SimpleGrantedAuthority("purchase:price"),
                        new SimpleGrantedAuthority("purchase:subcontract"),
                        new SimpleGrantedAuthority("purchase:requisition"),
                        new SimpleGrantedAuthority("base:supplier:status"),
                        new SimpleGrantedAuthority("biz:base"))));
    }

    private PurchaseOrderRequest orderReq(Long supplierId) {
        PurchaseOrderRequest req = new PurchaseOrderRequest();
        req.setSupplierId(supplierId);
        req.setOrderDate(LocalDate.now());
        PurchaseOrderRequest.Item item = new PurchaseOrderRequest.Item();
        item.setMaterialId(MATERIAL);
        item.setQuantity(new BigDecimal("10"));
        item.setPrice(new BigDecimal("10"));
        req.setItems(List.of(item));
        return req;
    }

    private PurchaseOrder approvedOrder() {
        PurchaseOrder order = orderService.create(orderReq(SUPPLIER));
        orderService.submit(order.getId());
        orderService.approve(order.getId());
        return order;
    }

    /** 按订单首个订单行造一张整行收货请求 */
    private ReceiveRequest receiveReq(PurchaseOrder order) {
        Long orderItemId = jdbc.queryForObject(
                "SELECT id FROM purchase_order_item WHERE order_id = ? AND deleted = FALSE ORDER BY id LIMIT 1",
                Long.class, order.getId());
        ReceiveRequest req = new ReceiveRequest();
        req.setOrderId(order.getId());
        req.setWarehouseId(WAREHOUSE);
        req.setReceiveDate(LocalDate.now());
        ReceiveRequest.Item line = new ReceiveRequest.Item();
        line.setOrderItemId(orderItemId);
        line.setQuantity(new BigDecimal("10"));
        req.setItems(List.of(line));
        return req;
    }

    private PurchaseQuotationRequest quotationReq() {
        PurchaseQuotationRequest req = new PurchaseQuotationRequest();
        req.setSupplierId(SUPPLIER);
        req.setQuotationDate(LocalDate.now());
        PurchaseQuotationRequest.Item item = new PurchaseQuotationRequest.Item();
        item.setMaterialId(MATERIAL);
        item.setQuantity(new BigDecimal("5"));
        item.setPrice(new BigDecimal("10"));
        item.setDiscountRate(BigDecimal.ZERO);
        req.setItems(new ArrayList<>(List.of(item)));
        return req;
    }

    private PurchasePriceAgreementRequest agreementReq() {
        PurchasePriceAgreementRequest req = new PurchasePriceAgreementRequest();
        req.setSupplierId(SUPPLIER);
        req.setMaterialId(MATERIAL);
        req.setPrice(new BigDecimal("9"));
        req.setValidFrom(LocalDate.now());
        return req;
    }

    private SubcontractSaveRequest subcontractReq() {
        SubcontractSaveRequest req = new SubcontractSaveRequest();
        req.setSupplierId(SUPPLIER);
        req.setWarehouseId(WAREHOUSE);
        req.setSubcontractDate(LocalDate.now());
        SubcontractSaveRequest.Item item = new SubcontractSaveRequest.Item();
        item.setMaterialId(MATERIAL);
        item.setQuantity(new BigDecimal("5"));
        item.setUnitPrice(new BigDecimal("2"));
        req.setItems(List.of(item));
        return req;
    }

    private PurchaseRequisitionRequest requisitionReq() {
        PurchaseRequisitionRequest req = new PurchaseRequisitionRequest();
        req.setRemark("M138 准入测试");
        PurchaseRequisitionRequest.Item item = new PurchaseRequisitionRequest.Item();
        item.setMaterialId(MATERIAL);
        item.setQuantity(new BigDecimal("10"));
        item.setPrice(new BigDecimal("10"));
        req.setItems(new ArrayList<>(List.of(item)));
        return req;
    }

    private boolean blockedFlag() {
        return Boolean.TRUE.equals(
                jdbc.queryForObject("SELECT blocked FROM base_supplier WHERE id = ?", Boolean.class, SUPPLIER));
    }

    private String reasonOf() {
        return jdbc.queryForObject("SELECT block_reason FROM base_supplier WHERE id = ?", String.class, SUPPLIER);
    }

    private Integer orderCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM purchase_order", Integer.class);
    }
}
