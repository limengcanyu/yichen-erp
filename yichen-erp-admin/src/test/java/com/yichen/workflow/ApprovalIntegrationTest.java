package com.yichen.workflow;

import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.spi.ApprovalBizType;
import com.yichen.openapi.dto.RequisitionProgressView;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.dto.StatusTransferRequest;
import com.yichen.inventory.dto.TransferRequest;
import com.yichen.inventory.entity.InvStock;
import com.yichen.inventory.service.InventoryService;
import com.yichen.inventory.service.InvStatusTransferService;
import com.yichen.inventory.service.InvTransferService;
import com.yichen.purchase.dto.PurchaseOrderRequest;
import com.yichen.purchase.dto.PurchaseRequisitionRequest;
import com.yichen.purchase.dto.ReceiveRequest;
import com.yichen.purchase.entity.PurchaseOrder;
import com.yichen.purchase.entity.PurchaseOrderItem;
import com.yichen.purchase.entity.PurchaseReceive;
import com.yichen.purchase.entity.PurchaseRequisition;
import com.yichen.purchase.mapper.PurchaseOrderItemMapper;
import com.yichen.purchase.service.PurchaseOrderService;
import com.yichen.purchase.service.PurchaseReceiveService;
import com.yichen.purchase.service.PurchaseRequisitionService;
import com.yichen.sales.dto.DeliveryRequest;
import com.yichen.sales.dto.SalesOrderRequest;
import com.yichen.sales.entity.SalesDelivery;
import com.yichen.sales.entity.SalesOrder;
import com.yichen.sales.entity.SalesOrderItem;
import com.yichen.sales.mapper.SalesOrderItemMapper;
import com.yichen.sales.service.SalesDeliveryService;
import com.yichen.sales.service.SalesOrderService;
import com.yichen.support.PostgresIntegrationTest;
import com.yichen.system.service.SysRoleService;
import com.yichen.workflow.dto.ApprovalRuleRequest;
import com.yichen.workflow.dto.ApprovalStateView;
import com.yichen.workflow.entity.SysApprovalLink;
import com.yichen.workflow.service.ApprovalEngine;
import com.yichen.workflow.service.ApprovalRuleService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 8 类单据接入审批链（M30 步骤 4）：走真实 Service + 真实 Flowable + 真实 PostgreSQL 18。
 *
 * <p>这里回答的是接入层的问题，不重复引擎内部逻辑（那在 {@link ApprovalEngineTest}）：</p>
 * <ul>
 *   <li><b>没配规则时老链路一点没变</b>：提交仍停 SUBMITTED、审核仍一次落地、库存照旧增减。</li>
 *   <li><b>配了规则后单据停在 SUBMITTED 等审</b>，业务落地推迟到「最后一步审批通过」，
 *       且入库/出库这类动库存的单据在待审批期间**不动库存**。</li>
 *   <li><b>MES 系统代审不被规则拦住</b>（M15 质量放行改走 markApproved）。</li>
 * </ul>
 */
@DisplayName("M30 单据接入审批链")
class ApprovalIntegrationTest extends PostgresIntegrationTest {

    private static final Long TENANT_ID = 1L;
    private static final Long SUBMITTER = 9901001L;
    private static final Long APPROVER = 9901002L;
    private static final Long ROLE_ID = 9901010L;
    /** 与 ApprovalEngineTest 的 TEST_WAREHOUSE 刻意不同：两个测试类同库跑，共用 code 会互相「幂等跳过」 */
    private static final String ROLE_CODE = "TEST_APPR_INT_WH";

    private static final Long SUPPLIER = 9900001L;
    private static final Long CUSTOMER = 9900002L;
    private static final Long MATERIAL = 9900003L;
    private static final Long WH_FROM = 9900004L;
    private static final Long WH_TO = 9900005L;

    @Autowired private PurchaseOrderService orderService;
    @Autowired private PurchaseRequisitionService requisitionService;
    @Autowired private PurchaseReceiveService receiveService;
    @Autowired private SalesOrderService salesOrderService;
    @Autowired private SalesDeliveryService salesDeliveryService;
    @Autowired private InvTransferService transferService;
    @Autowired private InvStatusTransferService statusTransferService;
    @Autowired private InventoryService inventoryService;
    @Autowired private ApprovalEngine engine;
    @Autowired private ApprovalRuleService ruleService;
    @Autowired private SysRoleService roleService;
    @Autowired private com.yichen.openapi.service.OpenApiQueryService queryService;

    @Autowired private BaseSupplierMapper supplierMapper;
    @Autowired private BaseCustomerMapper customerMapper;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;
    @Autowired private PurchaseOrderItemMapper orderItemMapper;
    @Autowired private SalesOrderItemMapper salesOrderItemMapper;

    private Long adminUserId;
    private Long adminRoleId;
    /** 实际落库的角色 id（按 code 回查，避免与其他测试类共用 code 时拿到自己写的假 id） */
    private Long roleId;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(TENANT_ID);
        SecurityContextHolder.clearContext();
        adminUserId = jdbc.queryForObject("SELECT id FROM sys_user WHERE username = 'admin'", Long.class);
        adminRoleId = jdbc.queryForObject("SELECT id FROM sys_role WHERE code = 'ADMIN' LIMIT 1", Long.class);
        jdbc.update("INSERT INTO sys_role (id, tenant_id, name, code, status, version, deleted, "
                        + "created_time, updated_time) "
                        + "SELECT ?, ?, '审批接入测试仓库角色', ?, 'ENABLED', 0, false, now(), now() "
                        + "WHERE NOT EXISTS (SELECT 1 FROM sys_role WHERE code = ?)",
                ROLE_ID, TENANT_ID, ROLE_CODE, ROLE_CODE);
        roleId = jdbc.queryForObject("SELECT id FROM sys_role WHERE code = ?", Long.class, ROLE_CODE);
        ensureUser(SUBMITTER, "appr_int_submitter");
        ensureUser(APPROVER, "appr_int_approver");

        // 业务表由基类按 pg_tables 清空，底座主数据要自己造
        jdbc.update("DELETE FROM inv_transaction WHERE material_id = ?", MATERIAL);
        jdbc.update("DELETE FROM inv_stock WHERE material_id = ?", MATERIAL);
        jdbc.update("DELETE FROM inv_stock_daily WHERE material_id = ?", MATERIAL);
        seedBaseData();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    // ================= 采购订单 =================

    @Test
    @DisplayName("没配规则：提交仍停 SUBMITTED，审核一次落地（接入前的老路径）")
    void orderWithoutRuleKeepsOldBehaviour() {
        PurchaseOrder order = newOrder("2", "100");

        as(SUBMITTER, "purchase:order:submit");
        orderService.submit(order.getId());
        assertEquals("SUBMITTED", reloadStatus("purchase_order", order.getId()));
        assertNull(engine.findRunning(ApprovalBizType.PURCHASE_ORDER, order.getId()),
                "没配规则不该起流程");

        as(APPROVER, "purchase:order:audit");
        orderService.approve(order.getId());
        assertEquals("APPROVED", reloadStatus("purchase_order", order.getId()));
        assertNotNull(jdbc.queryForObject(
                "SELECT auditor_id FROM purchase_order WHERE id = ?", Long.class, order.getId()),
                "审核人要落库");
    }

    @Test
    @DisplayName("配两级规则：提交起流程，第一级通过后仍 SUBMITTED，第二级通过才落地")
    void orderTwoStepApproval() {
        createRule(ApprovalBizType.PURCHASE_ORDER, "MANUAL", roleId, adminRoleId);
        PurchaseOrder order = newOrder("2", "100");

        as(SUBMITTER, "purchase:order:submit");
        orderService.submit(order.getId());
        assertEquals("SUBMITTED", reloadStatus("purchase_order", order.getId()));
        SysApprovalLink link = engine.findRunning(ApprovalBizType.PURCHASE_ORDER, order.getId());
        assertNotNull(link, "命中规则必须起流程");
        assertEquals(1, link.getCurrentStep());
        assertEquals(2, link.getTotalSteps());

        // 第一级：仓库角色的人通过
        as(APPROVER, "purchase:order:audit");
        orderService.approve(order.getId());
        assertEquals("SUBMITTED", reloadStatus("purchase_order", order.getId()), "第二级没走完前不能落地");
        assertEquals(2, engine.findRunning(ApprovalBizType.PURCHASE_ORDER, order.getId()).getCurrentStep());

        // 第二级：ADMIN 角色
        as(adminUserId, "purchase:order:audit");
        orderService.approve(order.getId());
        assertEquals("APPROVED", reloadStatus("purchase_order", order.getId()));
        assertEquals(adminUserId, jdbc.queryForObject(
                "SELECT auditor_id FROM purchase_order WHERE id = ?", Long.class, order.getId()),
                "最后一步的审批人就是审核人");
        assertNull(engine.findRunning(ApprovalBizType.PURCHASE_ORDER, order.getId()));
    }

    @Test
    @DisplayName("驳回：单据 REJECTED，驳回意见能从审批留痕读出来")
    void orderRejectKeepsReason() {
        createRule(ApprovalBizType.PURCHASE_ORDER, "MANUAL", roleId);
        PurchaseOrder order = newOrder("2", "100");

        as(SUBMITTER, "purchase:order:submit");
        orderService.submit(order.getId());

        as(APPROVER, "purchase:order:audit");
        orderService.reject(order.getId(), "单价偏高，重新谈");

        assertEquals("REJECTED", reloadStatus("purchase_order", order.getId()));
        ApprovalStateView state = engine.state(ApprovalBizType.PURCHASE_ORDER, order.getId());
        assertEquals("REJECTED", state.getStatus());
        assertEquals("单价偏高，重新谈", state.getRejectReason());
    }

    @Test
    @DisplayName("作废：在途流程一起撤掉，link 变 CANCELLED")
    void orderCloseCancelsRunningFlow() {
        createRule(ApprovalBizType.PURCHASE_ORDER, "MANUAL", roleId);
        PurchaseOrder order = newOrder("2", "100");

        as(SUBMITTER, "purchase:order:submit");
        orderService.submit(order.getId());

        as(APPROVER, "purchase:order:close");
        orderService.close(order.getId());
        assertEquals("CLOSED", reloadStatus("purchase_order", order.getId()));
        assertNull(engine.findRunning(ApprovalBizType.PURCHASE_ORDER, order.getId()),
                "作废后不能还有在途流程");
        assertEquals("CANCELLED", jdbc.queryForObject(
                "SELECT status FROM sys_approval_link WHERE biz_type = ? AND biz_id = ?",
                String.class, ApprovalBizType.PURCHASE_ORDER, order.getId()));
    }

    // ================= 请购单（MES 推送来源） =================

    @Test
    @DisplayName("MES 推送单命中 EXTERNAL 规则时进流程")
    void requisitionFromMesMatchesExternalRule() {
        createRule(ApprovalBizType.PURCHASE_REQUISITION, ApprovalBizType.SOURCE_EXTERNAL, roleId);
        PurchaseRequisition req = requisitionService.createFromSystem(requisitionRequest(), "MES-PR-1");
        assertEquals("SUBMITTED", reloadStatus("pur_requisition", req.getId()));
        assertNotNull(engine.findRunning(ApprovalBizType.PURCHASE_REQUISITION, req.getId()));
    }

    @Test
    @DisplayName("只配 MANUAL 规则时，MES 推送单不进流程（来源过滤生效）")
    void requisitionFromMesIgnoresManualRule() {
        createRule(ApprovalBizType.PURCHASE_REQUISITION, ApprovalBizType.SOURCE_MANUAL, roleId);
        PurchaseRequisition req = requisitionService.createFromSystem(requisitionRequest(), "MES-PR-2");
        assertEquals("SUBMITTED", reloadStatus("pur_requisition", req.getId()));
        assertNull(engine.findRunning(ApprovalBizType.PURCHASE_REQUISITION, req.getId()));
    }

    // ================= M31 开放接口的审批回执 =================

    @Test
    @DisplayName("M31：没起流程的请购单，进度接口给 approvalStatus=NONE（不是 APPROVED）")
    void requisitionProgressWithoutFlowReportsNone() {
        PurchaseRequisition req = requisitionService.createFromSystem(requisitionRequest(), "MES-PR-NONE");
        RequisitionProgressView view = progressOf(req);

        assertEquals("SUBMITTED", view.getStatus());
        assertEquals("NONE", view.getApprovalStatus(), "无规则停 SUBMITTED 时必须和『审批通过』区分开");
        assertNull(view.getRuleName());
        assertNull(view.getRejectReason());
    }

    @Test
    @DisplayName("M31：驳回后进度接口带出审批状态、规则名与驳回原文")
    void requisitionProgressCarriesRejectReason() {
        createRule(ApprovalBizType.PURCHASE_REQUISITION, ApprovalBizType.SOURCE_EXTERNAL, roleId);
        PurchaseRequisition req = requisitionService.createFromSystem(requisitionRequest(), "MES-PR-REJ");

        as(APPROVER, "purchase:requisition:audit");
        requisitionService.reject(req.getId(), "数量口径不对，按净需求重算");

        RequisitionProgressView view = progressOf(req);
        assertEquals("REJECTED", view.getStatus());
        assertEquals("REJECTED", view.getApprovalStatus());
        assertEquals("数量口径不对，按净需求重算", view.getRejectReason());
        assertEquals(ApprovalBizType.PURCHASE_REQUISITION + " 接入测试规则", view.getRuleName());
        assertEquals(1, view.getCurrentStep());
        assertEquals(1, view.getTotalSteps());
    }

    @Test
    @DisplayName("M31：两级审批走完一级时，进度接口给 RUNNING + 2/2")
    void requisitionProgressShowsRunningStep() {
        createRule(ApprovalBizType.PURCHASE_REQUISITION, ApprovalBizType.SOURCE_EXTERNAL, roleId, adminRoleId);
        PurchaseRequisition req = requisitionService.createFromSystem(requisitionRequest(), "MES-PR-RUN");

        as(APPROVER, "purchase:requisition:audit");
        requisitionService.approve(req.getId());

        RequisitionProgressView view = progressOf(req);
        assertEquals("SUBMITTED", view.getStatus(), "第二级没审完，单据状态不变");
        assertEquals("RUNNING", view.getApprovalStatus());
        assertEquals(2, view.getCurrentStep());
        assertEquals(2, view.getTotalSteps());
        assertNull(view.getRejectReason());
    }

    /** 走开放平台的服务层口径（Controller 只做参数校验，M31 断言的字段都在服务层） */
    private RequisitionProgressView progressOf(PurchaseRequisition req) {
        List<RequisitionProgressView> views = queryService.requisitionProgress(List.of(req.getDocNo()));
        assertEquals(1, views.size());
        return views.get(0);
    }

    // ================= 销售 =================

    @Test
    @DisplayName("销售订单配规则后要审批才能 APPROVED")
    void salesOrderNeedsApproval() {
        createRule(ApprovalBizType.SALES_ORDER, "MANUAL", roleId);
        SalesOrder order = newSalesOrder("3", "50");

        as(SUBMITTER, "sales:order:submit");
        salesOrderService.submit(order.getId());
        assertEquals("SUBMITTED", reloadStatus("sales_order", order.getId()));
        assertNotNull(engine.findRunning(ApprovalBizType.SALES_ORDER, order.getId()));

        as(APPROVER, "sales:order:audit");
        salesOrderService.approve(order.getId());
        assertEquals("APPROVED", reloadStatus("sales_order", order.getId()));
    }

    @Test
    @DisplayName("销售出库配规则后：待审批期间不扣库存，审批通过才扣")
    void salesDeliveryHoldsStockUntilApproved() {
        SalesOrder order = newSalesOrder("5", "50");
        as(SUBMITTER, "sales:order:submit");
        salesOrderService.submit(order.getId());
        as(APPROVER, "sales:order:audit");
        salesOrderService.approve(order.getId());
        assertEquals("APPROVED", reloadStatus("sales_order", order.getId()));

        // 先备货 10 件
        inventoryService.increase(MATERIAL, WH_FROM, "DEFAULT", new BigDecimal("10"),
                new BigDecimal("20"), "PUR_IN", "PURCHASE_RECEIVE", 1L, "SEED");
        createRule(ApprovalBizType.SALES_DELIVERY, "MANUAL", roleId);

        SalesDelivery delivery = newDelivery(order.getId(), "4");
        // 出库单没有独立 submit：首次点「审核」就是发起审批，所以发起人必须是提交人（防自审）
        as(SUBMITTER, "sales:delivery:audit");
        salesDeliveryService.approve(delivery.getId());
        assertEquals("SUBMITTED", reloadStatus("sales_delivery", delivery.getId()));
        assertEquals(0, qty().compareTo(new BigDecimal("10")), "审批期间库存不能动");

        as(APPROVER, "sales:delivery:audit");
        salesDeliveryService.approve(delivery.getId());
        assertEquals("APPROVED", reloadStatus("sales_delivery", delivery.getId()));
        assertEquals(0, qty().compareTo(new BigDecimal("6")), "审批通过才扣库存");
    }

    // ================= 采购入库 =================

    @Test
    @DisplayName("采购入库没配规则：点一次审核直接过账并加库存")
    void receiveWithoutRulePostsImmediately() {
        PurchaseReceive receive = newApprovedOrderThenReceive("3");
        as(SUBMITTER, "purchase:receive:audit");
        receiveService.approve(receive.getId());
        assertEquals("APPROVED", reloadStatus("purchase_receive", receive.getId()));
        assertEquals(0, qty().compareTo(new BigDecimal("3")));
    }

    @Test
    @DisplayName("采购入库配规则：审核只提交不库存，审批通过才入库")
    void receiveWithRuleWaitsForApproval() {
        PurchaseReceive receive = newApprovedOrderThenReceive("3");
        createRule(ApprovalBizType.PURCHASE_RECEIVE, "MANUAL", roleId);

        as(SUBMITTER, "purchase:receive:audit");
        receiveService.approve(receive.getId());
        assertEquals("SUBMITTED", reloadStatus("purchase_receive", receive.getId()));
        assertNull(stock(), "待审批期间不能入库");

        as(APPROVER, "purchase:receive:audit");
        receiveService.approve(receive.getId());
        assertEquals("APPROVED", reloadStatus("purchase_receive", receive.getId()));
        assertEquals(0, qty().compareTo(new BigDecimal("3")), "审批通过后入库");
    }

    // ================= 库存单 =================

    @Test
    @DisplayName("库存调拨配规则：审核变 SUBMITTED，不动库存")
    void transferWaitsForApproval() {
        inventoryService.increase(MATERIAL, WH_FROM, "DEFAULT", new BigDecimal("8"),
                new BigDecimal("5"), "PUR_IN", "PURCHASE_RECEIVE", 2L, "SEED");
        createRule(ApprovalBizType.INV_TRANSFER, "MANUAL", roleId);

        TransferRequest req = new TransferRequest();
        req.setFromWarehouseId(WH_FROM);
        req.setToWarehouseId(WH_TO);
        req.setTransferDate(LocalDate.now());
        TransferRequest.Item item = new TransferRequest.Item();
        item.setMaterialId(MATERIAL);
        item.setQuantity(new BigDecimal("3"));
        req.setItems(List.of(item));

        as(SUBMITTER, "inv:transfer:audit");
        var transfer = transferService.create(req);
        transferService.approve(transfer.getId());

        assertEquals("SUBMITTED", reloadStatus("inv_transfer", transfer.getId()));
        assertEquals(0, qty().compareTo(new BigDecimal("8")), "待审批期间调出仓不能扣");
        assertNull(inventoryService.getStock(MATERIAL, WH_TO, "DEFAULT"), "待审批期间调入仓不能加");
    }

    @Test
    @DisplayName("M15 质量放行走系统代审：即使配了规则也直接过账、不起流程")
    void qualityReleaseBypassesApprovalRule() {
        inventoryService.increase(MATERIAL, WH_FROM, "DEFAULT", new BigDecimal("5"),
                new BigDecimal("5"), "FIN_IN", "FINISHED_GOODS", 3L, "SEED");
        // 库存状态按「列」记（SAP MARD）：把 5 件从非限制搬到质检列，模拟待检品
        jdbc.update("UPDATE inv_stock SET quantity = 0, qc_qty = 5 "
                + "WHERE material_id = ? AND warehouse_id = ? AND batch_no = 'DEFAULT'", MATERIAL, WH_FROM);
        createRule(ApprovalBizType.INV_STATUS_TRANSFER, "MANUAL", roleId);

        StatusTransferRequest req = new StatusTransferRequest();
        req.setFromStatus(InventoryService.STATUS_QC);
        req.setToStatus(InventoryService.STATUS_UNRESTRICTED);
        StatusTransferRequest.Item item = new StatusTransferRequest.Item();
        item.setMaterialId(MATERIAL);
        item.setWarehouseId(WH_FROM);
        item.setQuantity(new BigDecimal("5"));
        req.setItems(List.of(item));

        var transfer = statusTransferService.create(req);
        // 与 OpenApiQualityReleaseService 一致：系统代审走 markApproved
        statusTransferService.markApproved(transfer.getId());

        assertEquals("APPROVED", reloadStatus("inv_status_transfer", transfer.getId()));
        assertNull(engine.findRunning(ApprovalBizType.INV_STATUS_TRANSFER, transfer.getId()),
                "系统代审不能起审批流");
        assertEquals(0, qty().compareTo(new BigDecimal("5")), "库存数量不变，只是状态换了");
    }

    @Test
    @DisplayName("驳回必须有意见：走流程时无意见报 10001，单据状态不变")
    void rejectRequiresCommentWhenFlowRunning() {
        createRule(ApprovalBizType.PURCHASE_ORDER, "MANUAL", roleId);
        PurchaseOrder order = newOrder("1", "10");

        as(SUBMITTER, "purchase:order:submit");
        orderService.submit(order.getId());

        as(APPROVER, "purchase:order:audit");
        var ex = assertThrows(com.yichen.common.BusinessException.class,
                () -> orderService.reject(order.getId(), "  "));
        assertEquals(10001, ex.getCode());
        assertEquals("SUBMITTED", reloadStatus("purchase_order", order.getId()));
    }

    @Test
    @DisplayName("角色仍被规则当审批人时删不掉；规则删掉后可以删")
    void deleteRoleBlockedByRuleReference() {
        // 专用临时角色：不能动 roleId，否则本类其他用例的审批人会「角色已删」（逻辑删除后幂等插入也会跳过）
        final long tmpRoleId = 9901011L;
        final String tmpCode = "TEST_APPR_INT_DEL";
        jdbc.update("INSERT INTO sys_role (id, tenant_id, name, code, status, version, deleted, "
                        + "created_time, updated_time) "
                        + "SELECT ?, ?, '待删测试角色', ?, 'ENABLED', 0, false, now(), now() "
                        + "WHERE NOT EXISTS (SELECT 1 FROM sys_role WHERE code = ?)",
                tmpRoleId, TENANT_ID, tmpCode, tmpCode);
        Long tmp = jdbc.queryForObject("SELECT id FROM sys_role WHERE code = ?", Long.class, tmpCode);
        createRule(ApprovalBizType.PURCHASE_REQUISITION, ApprovalBizType.SOURCE_MANUAL, tmp);

        var ex = assertThrows(com.yichen.common.BusinessException.class,
                () -> roleService.deleteRole(tmp));
        assertEquals(10001, ex.getCode());
        assertTrue(ex.getMessage().contains("审批规则"), ex.getMessage());
        assertNotNull(roleService.getById(tmp), "被拒绝后角色必须还在");

        // 规则删掉 → 不再被引用 → 可以删
        Long ruleId = jdbc.queryForObject(
                "SELECT id FROM sys_approval_rule WHERE tenant_id = ? AND biz_type = ? ORDER BY id DESC LIMIT 1",
                Long.class, TENANT_ID, ApprovalBizType.PURCHASE_REQUISITION);
        ruleService.delete(ruleId);
        roleService.deleteRole(tmp);
        assertNull(roleService.getById(tmp));
    }

    // ---------------- 造数 ----------------

    private void seedBaseData() {
        if (supplierMapper.selectById(SUPPLIER) == null) {
            BaseSupplier supplier = new BaseSupplier();
            supplier.setId(SUPPLIER);
            supplier.setCode("APPR-SUP");
            supplier.setName("审批接入测试供应商");
            supplier.setStatus("ENABLED");
            supplier.setDeleted(false);
            supplierMapper.insert(supplier);
        }
        if (customerMapper.selectById(CUSTOMER) == null) {
            BaseCustomer customer = new BaseCustomer();
            customer.setId(CUSTOMER);
            customer.setCode("APPR-CUS");
            customer.setName("审批接入测试客户");
            customer.setStatus("ENABLED");
            customer.setDeleted(false);
            customerMapper.insert(customer);
        }
        if (materialMapper.selectById(MATERIAL) == null) {
            BaseMaterial material = new BaseMaterial();
            material.setId(MATERIAL);
            material.setCode("APPR-MAT");
            material.setName("审批接入测试物料");
            material.setUnit("PCS");
            material.setStatus("ENABLED");
            material.setDeleted(false);
            materialMapper.insert(material);
        }
        for (Long id : List.of(WH_FROM, WH_TO)) {
            if (warehouseMapper.selectById(id) == null) {
                BaseWarehouse warehouse = new BaseWarehouse();
                warehouse.setId(id);
                warehouse.setCode("APPR-WH-" + id);
                warehouse.setName("审批接入测试仓" + id);
                warehouse.setStatus("ENABLED");
                warehouse.setDeleted(false);
                warehouseMapper.insert(warehouse);
            }
        }
    }

    private void ensureUser(Long id, String username) {
        jdbc.update("INSERT INTO sys_user (id, tenant_id, username, password, real_name, status, version, "
                        + "deleted, created_time, updated_time) "
                        + "SELECT ?, tenant_id, ?, password, ?, 'ENABLED', 0, false, now(), now() "
                        + "FROM sys_user WHERE username = 'admin'",
                id, username, username);
        jdbc.update("INSERT INTO sys_user_role (id, user_id, role_id, created_time) VALUES (?, ?, ?, now()) "
                + "ON CONFLICT DO NOTHING", id + roleId, id, roleId);
    }

    private void createRule(String bizType, String source, Long... roleIds) {
        ApprovalRuleRequest request = new ApprovalRuleRequest();
        request.setName(bizType + " 接入测试规则");
        request.setBizType(bizType);
        request.setSource(source);
        request.setMinAmount(BigDecimal.ZERO);
        request.setPriority(100);
        List<ApprovalRuleRequest.Step> steps = new ArrayList<>();
        for (int i = 0; i < roleIds.length; i++) {
            ApprovalRuleRequest.Step step = new ApprovalRuleRequest.Step();
            step.setStepName("第 " + (i + 1) + " 级");
            step.setRoleId(roleIds[i]);
            steps.add(step);
        }
        request.setSteps(steps);
        ruleService.create(request);
    }

    private PurchaseOrder newOrder(String qty, String price) {
        PurchaseOrderRequest req = new PurchaseOrderRequest();
        req.setSupplierId(SUPPLIER);
        req.setOrderDate(LocalDate.now());
        PurchaseOrderRequest.Item item = new PurchaseOrderRequest.Item();
        item.setMaterialId(MATERIAL);
        item.setQuantity(new BigDecimal(qty));
        item.setPrice(new BigDecimal(price));
        req.setItems(List.of(item));
        return orderService.create(req);
    }

    private PurchaseRequisitionRequest requisitionRequest() {
        PurchaseRequisitionRequest req = new PurchaseRequisitionRequest();
        req.setRequestDate(LocalDate.now());
        PurchaseRequisitionRequest.Item item = new PurchaseRequisitionRequest.Item();
        item.setMaterialId(MATERIAL);
        item.setQuantity(new BigDecimal("4"));
        item.setPrice(new BigDecimal("10"));
        req.setItems(List.of(item));
        return req;
    }

    private SalesOrder newSalesOrder(String qty, String price) {
        SalesOrderRequest req = new SalesOrderRequest();
        req.setCustomerId(CUSTOMER);
        req.setOrderDate(LocalDate.now());
        SalesOrderRequest.Item item = new SalesOrderRequest.Item();
        item.setMaterialId(MATERIAL);
        item.setQuantity(new BigDecimal(qty));
        item.setPrice(new BigDecimal(price));
        item.setDeliveryDate(LocalDate.now().plusDays(3));
        req.setItems(List.of(item));
        return salesOrderService.create(req);
    }

    private SalesDelivery newDelivery(Long orderId, String qty) {
        SalesOrderItem orderItem = salesOrderItemMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<SalesOrderItem>()
                        .eq(SalesOrderItem::getOrderId, orderId)).get(0);
        DeliveryRequest req = new DeliveryRequest();
        req.setOrderId(orderId);
        req.setWarehouseId(WH_FROM);
        req.setDeliveryDate(LocalDate.now());
        DeliveryRequest.Item item = new DeliveryRequest.Item();
        item.setOrderItemId(orderItem.getId());
        item.setQuantity(new BigDecimal(qty));
        req.setItems(List.of(item));
        return salesDeliveryService.create(req);
    }

    /** 造一张已审核采购订单 + 一张入库草稿 */
    private PurchaseReceive newApprovedOrderThenReceive(String qty) {
        PurchaseOrder order = newOrder(qty, "30");
        as(SUBMITTER, "purchase:order:submit");
        orderService.submit(order.getId());
        as(APPROVER, "purchase:order:audit");
        orderService.approve(order.getId());
        PurchaseOrderItem orderItem = orderItemMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<PurchaseOrderItem>()
                        .eq(PurchaseOrderItem::getOrderId, order.getId())).get(0);
        ReceiveRequest req = new ReceiveRequest();
        req.setOrderId(order.getId());
        req.setWarehouseId(WH_FROM);
        req.setReceiveDate(LocalDate.now());
        ReceiveRequest.Item item = new ReceiveRequest.Item();
        item.setOrderItemId(orderItem.getId());
        item.setQuantity(new BigDecimal(qty));
        req.setItems(List.of(item));
        return receiveService.create(req);
    }

    private void as(Long userId, String permission) {
        List<GrantedAuthority> authorities = new ArrayList<>();
        if (permission != null) {
            authorities.add(new SimpleGrantedAuthority(permission));
        }
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId, null, authorities));
    }

    private String reloadStatus(String table, Long id) {
        return jdbc.queryForObject("SELECT status FROM " + table + " WHERE id = ?", String.class, id);
    }

    private InvStock stock() {
        return inventoryService.getStock(MATERIAL, WH_FROM, "DEFAULT");
    }

    private BigDecimal qty() {
        InvStock stock = stock();
        return stock == null ? BigDecimal.ZERO : stock.getQuantity();
    }
}
