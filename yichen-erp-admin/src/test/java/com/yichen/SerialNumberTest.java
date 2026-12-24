package com.yichen;

import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.base.service.SerialService;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.dto.CheckRequest;
import com.yichen.inventory.dto.IssueResult;
import com.yichen.inventory.dto.TransferRequest;
import com.yichen.inventory.entity.InvStock;
import com.yichen.inventory.service.InvCheckService;
import com.yichen.inventory.service.InvTransferService;
import com.yichen.inventory.service.InventoryService;
import com.yichen.purchase.dto.PurchaseOrderRequest;
import com.yichen.purchase.dto.ReceiveRequest;
import com.yichen.purchase.dto.ReturnCreateRequest;
import com.yichen.purchase.entity.PurchaseOrder;
import com.yichen.purchase.entity.PurchaseReceive;
import com.yichen.purchase.entity.PurchaseReturn;
import com.yichen.purchase.service.PurchaseOrderService;
import com.yichen.purchase.service.PurchaseReceiveService;
import com.yichen.purchase.service.PurchaseReturnService;
import com.yichen.report.dto.SerialSearchRow;
import com.yichen.report.dto.SerialTraceView;
import com.yichen.report.service.SerialTraceService;
import com.yichen.sales.dto.DeliveryRequest;
import com.yichen.sales.dto.SalesOrderRequest;
import com.yichen.sales.dto.SalesReturnCreateRequest;
import com.yichen.sales.entity.SalesDelivery;
import com.yichen.sales.entity.SalesOrder;
import com.yichen.sales.entity.SalesReturn;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 序列号管理（M65）：一件一桶、逐件校验、全链路追溯。
 *
 * <p>核心不变量（{@code docs/serial-number-design.md} D1/D4）：序列号就是 {@code inv_stock.batch_no}，
 * 所以序列号物料天然「数量恒为 1、桶名为序列号」——库存/成本/FIFO/盘点/调拨/估值全部沿用既有逻辑，
 * 本组用例锁住的是<b>入口校验</b>（不给序列号、数量与个数不一致、重复入库、跨批自动分配）
 * 与<b>追溯链</b>（流水派生，不建关系表）。</p>
 */
class SerialNumberTest extends PostgresIntegrationTest {

    private static final Long SUPPLIER = 880921L;
    private static final Long CUSTOMER = 880922L;
    private static final Long WH1 = 880923L;
    private static final Long WH2 = 880924L;
    /** 按序列号管理的原料 */
    private static final Long SERIAL_MAT = 880925L;
    /** 按序列号管理的成品 */
    private static final Long SERIAL_FG = 880926L;
    /** 按批次管理的物料（对照组） */
    private static final Long LOT_MAT = 880927L;
    /** 不追踪的物料（对照组） */
    private static final Long NONE_MAT = 880928L;

    @Autowired private InventoryService inventoryService;
    @Autowired private SerialService serialService;
    @Autowired private SerialTraceService traceService;
    @Autowired private PurchaseOrderService purchaseOrderService;
    @Autowired private PurchaseReceiveService purchaseReceiveService;
    @Autowired private PurchaseReturnService purchaseReturnService;
    @Autowired private SalesOrderService salesOrderService;
    @Autowired private SalesDeliveryService salesDeliveryService;
    @Autowired private SalesReturnService salesReturnService;
    @Autowired private InvTransferService transferService;
    @Autowired private InvCheckService checkService;

    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseSupplierMapper supplierMapper;
    @Autowired private BaseCustomerMapper customerMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        // 本类要一条链走完「采购审核 → 入库 → 出库 → 退货 → 委外 → 盘点/调拨」，
        // 权限一次给全，避免在用例中途反复切身份（切换本身也是一种造数噪音）
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(1L, null, List.of(
                        new SimpleGrantedAuthority("sales:return"),
                        new SimpleGrantedAuthority("sales:delivery"),
                        new SimpleGrantedAuthority("purchase:order"),
                        new SimpleGrantedAuthority("purchase:order:audit"),
                        new SimpleGrantedAuthority("purchase:receive"),
                        new SimpleGrantedAuthority("purchase:receive:audit"),
                        new SimpleGrantedAuthority("purchase:return"),
                        new SimpleGrantedAuthority("purchase:return:audit"),
                        new SimpleGrantedAuthority("purchase:subcontract"),
                        new SimpleGrantedAuthority("inv:check"),
                        new SimpleGrantedAuthority("inv:transfer"),
                        new SimpleGrantedAuthority("base:serial"))));
        seedBaseData();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- 档案与校验（例 1~10）

    @Test
    @DisplayName("1 物料追踪方式 tracking=SERIAL 保存/回读")
    void trackingRoundTrip() {
        BaseMaterial material = materialMapper.selectById(SERIAL_MAT);
        assertEquals("SERIAL", material.getTracking(), "种子里就该是 SERIAL");
        material.setTracking("LOT");
        materialMapper.updateById(material);
        assertEquals("LOT", materialMapper.selectById(SERIAL_MAT).getTracking());
        assertTrue(serialService.isSerialManaged(SERIAL_MAT) == false, "LOT 不算序列号管理");
    }

    @Test
    @DisplayName("2 采购入库 2 个序列号：两个桶各 1 件，档案自动建 2 条")
    void receiveBuildsSerialBuckets() {
        receive(SERIAL_MAT, "2", "SN-A1,SN-A2");

        assertEquals(1, qty("SN-A1").intValue(), "一个序列号就是一个桶，桶内恒 1 件");
        assertEquals(1, qty("SN-A2").intValue());
        assertEquals(0, qty("DEFAULT").intValue(), "序列号物料不允许出现 DEFAULT 桶");
        assertEquals(2, countSerials(SERIAL_MAT), "首次入库即建档");
        Map<String, Object> serial = jdbc.queryForMap(
                "SELECT source_type, status FROM base_serial WHERE serial_no = 'SN-A1'");
        assertEquals("PURCHASE", serial.get("SOURCE_TYPE"));
        assertEquals("ACTIVE", serial.get("STATUS"));
    }

    @Test
    @DisplayName("3 序列号物料不给序列号：10001 拒绝，库存不动")
    void receiveWithoutSerialRejected() {
        BusinessException ex = assertThrows(BusinessException.class,
                () -> receive(SERIAL_MAT, "1", null));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("序列号"), "提示要说清是序列号问题：" + ex.getMessage());
        assertDecimal("0", totalStock(SERIAL_MAT), "拒绝必须是整单回滚，不能半信半疑地落库");
    }

    @Test
    @DisplayName("4 数量 2 只给 1 个序列号：10001 数量与个数不一致")
    void receiveSerialCountMismatch() {
        BusinessException ex = assertThrows(BusinessException.class,
                () -> receive(SERIAL_MAT, "2", "SN-B1"));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("不一致"), ex.getMessage());
        assertDecimal("0", totalStock(SERIAL_MAT));
    }

    @Test
    @DisplayName("5 同一物料重复序列号二次入库：30002 拦截")
    void duplicateSerialWithStockRejected() {
        receive(SERIAL_MAT, "1", "SN-C1");
        BusinessException ex = assertThrows(BusinessException.class,
                () -> receive(SERIAL_MAT, "1", "SN-C1"));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("已有库存在账"), ex.getMessage());
        assertEquals(1, qty("SN-C1").intValue(), "被拒后不能把原来的 1 件也冲掉");
    }

    @Test
    @DisplayName("6 不同物料使用同一序列号字符串：允许（唯一键是物料+序列号）")
    void sameSerialOnDifferentMaterialAllowed() {
        receive(SERIAL_MAT, "1", "SN-D1");
        receive(SERIAL_FG, "1", "SN-D1");
        // 注意：qty(batchNo) 是跨物料求和，两个物料各 1 件合计 2，这里必须按「物料 + 序列号」看
        assertDecimal("1", qtyOf(SERIAL_MAT, "SN-D1"));
        assertDecimal("1", qtyOf(SERIAL_FG, "SN-D1"));
        assertEquals(1, countSerials(SERIAL_MAT));
        assertEquals(1, countSerials(SERIAL_FG));
    }

    @Test
    @DisplayName("7 销售出库指定序列号：只扣该桶，另一件不动")
    void deliveryPicksSpecificSerial() {
        receive(SERIAL_MAT, "2", "SN-E1,SN-E2");
        deliver(SERIAL_MAT, "1", "SN-E2", "10");
        assertEquals(1, qty("SN-E1").intValue());
        assertEquals(0, qty("SN-E2").intValue());
        assertDecimal("1", totalStock(SERIAL_MAT));
    }

    @Test
    @DisplayName("8 销售出库指定不在库的序列号：30001 库存不足")
    void deliveryUnknownSerialRejected() {
        receive(SERIAL_MAT, "1", "SN-F1");
        BusinessException ex = assertThrows(BusinessException.class,
                () -> deliver(SERIAL_MAT, "1", "SN-F9", "10"));
        assertEquals(ErrorCode.STOCK_NOT_ENOUGH.getCode(), ex.getCode());
        assertDecimal("1", totalStock(SERIAL_MAT), "失败必须回滚");
    }

    @Test
    @DisplayName("9 序列号物料不指定序列号出库：10001 拒绝（禁止跨批自动分配）")
    void deliveryWithoutSerialRejected() {
        receive(SERIAL_MAT, "1", "SN-G1");
        BusinessException ex = assertThrows(BusinessException.class,
                () -> deliver(SERIAL_MAT, "1", null, "10"));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("逐件指定序列号"), ex.getMessage());
        assertDecimal("1", totalStock(SERIAL_MAT));
    }

    @Test
    @DisplayName("10 序列号物料数量 1.5：10001（数量与个数不一致 / 每件必须整数）")
    void fractionalQuantityRejected() {
        BusinessException ex = assertThrows(BusinessException.class,
                () -> inventoryService.increaseForLine(SERIAL_MAT, WH1, (String) null, "SN-H1,SN-H2",
                        new BigDecimal("1.5"), new BigDecimal("10"),
                        "PUR_IN", "TEST", 1L, "T-10", null, null));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertDecimal("0", totalStock(SERIAL_MAT));
    }

    // ---------------------------------------------------------------- 追溯（例 11~12）

    @Test
    @DisplayName("11 追溯正查：采购 SN-I1 → 工单领料 → 成品 SN-I9 → 卖给客户，四段齐全")
    void traceForwardChain() {
        receive(SERIAL_MAT, "1", "SN-I1");
        // 工单领料 + 完工（MES 侧由开放接口写入，这里直接调同一服务，biz_id 共用工单 id）
        long workOrderId = 990001L;
        inventoryService.issue(SERIAL_MAT, WH1, "SN-I1", BigDecimal.ONE,
                "MES_OUT", "MES_WORK_ORDER", workOrderId, "WO-TRACE");
        receiveFromProduction(SERIAL_FG, "SN-I9", "WO-TRACE", workOrderId);
        deliver(SERIAL_FG, "1", "SN-I9", "99");

        SerialTraceView view = traceService.trace("SN-I9");
        assertEquals("SOLD", view.getStatus());
        assertEquals("已售出", view.getStatusName());
        assertEquals("SN-I9", view.getSerialNo());
        assertTrue(view.getEvents().size() >= 2, "至少要有完工入库 + 销售出库两条");
        assertTrue(view.getEvents().stream().anyMatch(e -> "SALE_OUT".equals(e.getTransType())
                        && CUSTOMER_NAME.equals(e.getPartnerName())),
                "销售出库那行要带出客户名，否则追溯答不出「卖给谁」");
        assertEquals("WO-TRACE", view.getWorkOrderNo());
        assertTrue(view.getWorkOrderComponents().stream()
                        .anyMatch(c -> "SN-I1".equals(c.getBatchNo())),
                "工单用料里要能看到被消耗的原料序列号");
    }

    @Test
    @DisplayName("12 追溯反查：客户 → 买到的序列号清单")
    void traceBackwardByCustomer() {
        receive(SERIAL_FG, "1", "SN-J1");
        deliver(SERIAL_FG, "1", "SN-J1", "88");

        List<SerialSearchRow> rows = traceService.searchByCustomer(CUSTOMER, "SN-J1", null);
        assertEquals(1, rows.size());
        assertEquals("SN-J1", rows.get(0).getSerialNo());
        assertEquals(CUSTOMER_NAME, rows.get(0).getCustomerName());
        assertTrue(traceService.searchByCustomer(CUSTOMER, "不存在的号", null).isEmpty());
    }

    // ---------------------------------------------------------------- 对照组（例 13~14）

    @Test
    @DisplayName("13 LOT 物料行为不变：仍走 base_batch，不产生 base_serial")
    void lotMaterialUnchanged() {
        receive(LOT_MAT, "5", null);
        assertEquals(5, qty("B-LOT-01").intValue());
        assertEquals(0, countSerials(LOT_MAT), "LOT 物料不许写序列号档案");
        Integer batches = jdbc.queryForObject(
                "SELECT COUNT(*) FROM base_batch WHERE material_id = ?", Integer.class, LOT_MAT);
        assertTrue(batches != null && batches > 0, "批次档案照旧要建");
    }

    @Test
    @DisplayName("14 NONE 物料行为不变：仍落 DEFAULT 桶")
    void noneMaterialUnchanged() {
        receive(NONE_MAT, "3", null);
        assertEquals(3, qty("DEFAULT").intValue());
        assertEquals(0, countSerials(NONE_MAT));
    }

    // ---------------------------------------------------------------- 既有单据兼容（例 15~16）

    @Test
    @DisplayName("15 调拨序列号桶：位置变了、件数不变、追溯能看出在另一个仓")
    void transferMovesSerialBucket() {
        receive(SERIAL_MAT, "1", "SN-K1");
        TransferRequest req = new TransferRequest();
        req.setFromWarehouseId(WH1);
        req.setToWarehouseId(WH2);
        req.setTransferDate(LocalDate.now());
        TransferRequest.Item item = new TransferRequest.Item();
        item.setMaterialId(SERIAL_MAT);
        item.setBatchNo("SN-K1");
        item.setQuantity(BigDecimal.ONE);
        req.setItems(List.of(item));
        transferService.approve(transferService.create(req).getId());

        assertDecimal("0", qtyIn(WH1, "SN-K1"));
        assertDecimal("1", qtyIn(WH2, "SN-K1"));
        SerialTraceView view = traceService.trace("SN-K1");
        assertEquals("IN_STOCK", view.getStatus());
        assertEquals(WH2_NAME, view.getOnHand().get(0).getWarehouseName());
    }

    @Test
    @DisplayName("16 盘点把整个序列号桶盘亏：数量归 0、档案仍在、状态离开「在库」")
    void checkLossEmptiesSerialBucket() {
        receive(SERIAL_MAT, "1", "SN-L1");
        CheckRequest req = new CheckRequest();
        req.setWarehouseId(WH1);
        req.setCheckDate(LocalDate.now());
        CheckRequest.Item item = new CheckRequest.Item();
        item.setMaterialId(SERIAL_MAT);
        item.setBatchNo("SN-L1");
        item.setRealQty(BigDecimal.ZERO);
        req.setItems(List.of(item));
        checkService.approve(checkService.create(req).getId());

        assertEquals(0, qty("SN-L1").intValue());
        assertEquals(1, countSerials(SERIAL_MAT), "档案不能被库存变动删掉");
        SerialTraceView view = traceService.trace("SN-L1");
        assertTrue(!"IN_STOCK".equals(view.getStatus()), "无在库量就不能再显示在库");
    }

    // ---------------------------------------------------------------- 其他入口（例 17~20）

    @Test
    @DisplayName("17 开放接口/MES 领料出库带 serialNos：扣对应桶，重复出库被库存拦住")
    void mesIssueWithSerialNos() {
        receive(SERIAL_MAT, "2", "SN-M1,SN-M2");
        IssueResult result = inventoryService.issueForLine(SERIAL_MAT, WH1, null, "SN-M1", BigDecimal.ONE,
                "MES_OUT", "MES_ISSUE", 7001L, "MI-1", null);
        assertEquals(0, "1".compareTo(result.getTotalQty().toPlainString()));
        assertEquals(0, qty("SN-M1").intValue());
        assertEquals(1, qty("SN-M2").intValue());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> inventoryService.issueForLine(SERIAL_MAT, WH1, null, "SN-M1", BigDecimal.ONE,
                        "MES_OUT", "MES_ISSUE", 7002L, "MI-2", null));
        assertEquals(ErrorCode.STOCK_NOT_ENOUGH.getCode(), ex.getCode());
    }

    @Test
    @DisplayName("18 委外发料/收货走同一入口：发料扣桶、收货成品建档")
    void subcontractIssueAndReceiptSerial() {
        receive(SERIAL_MAT, "1", "SN-N1");
        inventoryService.issueForLine(SERIAL_MAT, WH1, null, "SN-N1", BigDecimal.ONE,
                "SUBCON_OUT", "SUBCONTRACT_ISSUE", 7101L, "SC-1");
        assertEquals(0, qty("SN-N1").intValue());

        inventoryService.increaseForLine(SERIAL_FG, WH1, (String) null, "SN-N9", BigDecimal.ONE,
                new BigDecimal("50"), "SUBCON_IN", "SUBCONTRACT_RECEIPT", 7102L, "SC-2", null, null);
        assertEquals(1, qty("SN-N9").intValue());
        Map<String, Object> serial = jdbc.queryForMap(
                "SELECT source_type FROM base_serial WHERE serial_no = 'SN-N9'");
        assertEquals("PRODUCTION", serial.get("SOURCE_TYPE"), "委外收货的成品来源算生产");
    }

    @Test
    @DisplayName("19 销售退货退回已卖的序列号：桶回补、档案不重建、来源不变")
    void salesReturnRestoresSerialBucket() {
        receive(SERIAL_MAT, "1", "SN-O1");
        Long delivery = deliver(SERIAL_MAT, "1", "SN-O1", "20");
        assertEquals(0, qty("SN-O1").intValue());

        SalesReturnCreateRequest req = new SalesReturnCreateRequest();
        req.setDeliveryId(delivery);
        req.setReturnDate(LocalDate.now());
        req.setReturnReason("QUALITY");
        SalesReturnCreateRequest.Item item = new SalesReturnCreateRequest.Item();
        item.setDeliveryItemId(deliveryItemId(delivery));
        item.setQuantity(BigDecimal.ONE);
        item.setSerialNos("SN-O1");
        req.setItems(new ArrayList<>(List.of(item)));
        SalesReturn ret = salesReturnService.create(req);
        salesReturnService.approve(ret.getId());

        assertEquals(1, qty("SN-O1").intValue(), "退货必须把货放回同名桶");
        assertEquals(1, countSerials(SERIAL_MAT), "档案不能被重建出第二条");
        assertEquals("PURCHASE", jdbc.queryForObject(
                "SELECT source_type FROM base_serial WHERE serial_no = 'SN-O1'", String.class),
                "来源仍是原采购，退货不改档案来源");
    }

    @Test
    @DisplayName("20 采购退货按序列号退给供应商：桶清零；再入库同一序列号放行")
    void purchaseReturnBySerial() {
        PurchaseReceive receive = receive(SERIAL_MAT, "1", "SN-P1");
        Long receiveItemId = jdbc.queryForObject(
                "SELECT id FROM purchase_receive_item WHERE receive_id = ? ORDER BY id LIMIT 1",
                Long.class, receive.getId());

        ReturnCreateRequest req = new ReturnCreateRequest();
        req.setSupplierId(SUPPLIER);
        req.setWarehouseId(WH1);
        req.setReturnDate(LocalDate.now());
        req.setReturnReason("QUALITY");
        ReturnCreateRequest.Item item = new ReturnCreateRequest.Item();
        item.setReceiveItemId(receiveItemId);
        item.setQuantity(BigDecimal.ONE);
        item.setSerialNos("SN-P1");
        req.setItems(new ArrayList<>(List.of(item)));
        PurchaseReturn ret = purchaseReturnService.create(req);
        purchaseReturnService.approve(ret.getId());

        assertEquals(0, qty("SN-P1").intValue(), "退给供应商后该件不在库");
        // 桶已清零 = 这件的库存在账为 0，重新入库应当放行（不需要加「已退货」标记）
        receive(SERIAL_MAT, "1", "SN-P1");
        assertEquals(1, qty("SN-P1").intValue());
        assertEquals(1, countSerials(SERIAL_MAT), "同一物料同一序列号只应有一条档案");
    }

    // ---------------------------------------------------------------- 造数与断言辅助

    private static final String CUSTOMER_NAME = "序列号测试客户";
    private static final String WH2_NAME = "序列号测试仓二";

    /** 采购订单 → 入库（数量与 serialNos 由用例给） */
    private PurchaseReceive receive(Long materialId, String qty, String serialNos) {
        PurchaseOrderRequest orderReq = new PurchaseOrderRequest();
        orderReq.setSupplierId(SUPPLIER);
        orderReq.setOrderDate(LocalDate.now());
        PurchaseOrderRequest.Item orderItem = new PurchaseOrderRequest.Item();
        orderItem.setMaterialId(materialId);
        orderItem.setQuantity(new BigDecimal(qty));
        orderItem.setPrice(new BigDecimal("10"));
        orderReq.setItems(new ArrayList<>(List.of(orderItem)));
        PurchaseOrder order = purchaseOrderService.create(orderReq);
        // M30 起采购订单接审批：未审核不允许生成入库单（30002）
        purchaseOrderService.submit(order.getId());
        purchaseOrderService.approve(order.getId());

        Long orderItemId = jdbc.queryForObject(
                "SELECT id FROM purchase_order_item WHERE order_id = ? ORDER BY id LIMIT 1",
                Long.class, order.getId());
        ReceiveRequest req = new ReceiveRequest();
        req.setOrderId(order.getId());
        req.setWarehouseId(WH1);
        req.setReceiveDate(LocalDate.now());
        ReceiveRequest.Item item = new ReceiveRequest.Item();
        item.setOrderItemId(orderItemId);
        item.setQuantity(new BigDecimal(qty));
        item.setSerialNos(serialNos);
        // LOT 对照组的批次号写死一个，NONE 对照组留空落 DEFAULT
        if (LOT_MAT.equals(materialId)) {
            item.setBatchNo("B-LOT-01");
        }
        req.setItems(new ArrayList<>(List.of(item)));
        PurchaseReceive receive = purchaseReceiveService.create(req);
        purchaseReceiveService.approve(receive.getId());
        return receive;
    }

    /** 完工入库（模拟 MES 完工，biz_id 共用工单 id 才能被追溯串起来） */
    private void receiveFromProduction(Long materialId, String serialNo, String workOrderNo, Long workOrderId) {
        inventoryService.increaseForLine(materialId, WH1, (String) null, serialNo, BigDecimal.ONE,
                new BigDecimal("60"), "MES_IN", "MES_WORK_ORDER", workOrderId, workOrderNo, null, null);
    }

    /** 销售订单 → 出库（返回出库单 id，供退货用例用） */
    private Long deliver(Long materialId, String qty, String serialNos, String price) {
        SalesOrderRequest orderReq = new SalesOrderRequest();
        orderReq.setCustomerId(CUSTOMER);
        orderReq.setOrderDate(LocalDate.now());
        SalesOrderRequest.Item orderItem = new SalesOrderRequest.Item();
        orderItem.setMaterialId(materialId);
        orderItem.setQuantity(new BigDecimal(qty));
        orderItem.setPrice(new BigDecimal(price));
        orderReq.setItems(new ArrayList<>(List.of(orderItem)));
        SalesOrder order = salesOrderService.create(orderReq);
        salesOrderService.submit(order.getId());
        salesOrderService.approve(order.getId());

        Long orderItemId = jdbc.queryForObject(
                "SELECT id FROM sales_order_item WHERE order_id = ? ORDER BY id LIMIT 1",
                Long.class, order.getId());
        DeliveryRequest req = new DeliveryRequest();
        req.setOrderId(order.getId());
        req.setWarehouseId(WH1);
        req.setDeliveryDate(LocalDate.now());
        DeliveryRequest.Item item = new DeliveryRequest.Item();
        item.setOrderItemId(orderItemId);
        item.setQuantity(new BigDecimal(qty));
        item.setSerialNos(serialNos);
        req.setItems(new ArrayList<>(List.of(item)));
        SalesDelivery delivery = salesDeliveryService.create(req);
        salesDeliveryService.approve(delivery.getId());
        return delivery.getId();
    }

    private Long deliveryItemId(Long deliveryId) {
        return jdbc.queryForObject(
                "SELECT id FROM sales_delivery_item WHERE delivery_id = ? ORDER BY id LIMIT 1",
                Long.class, deliveryId);
    }

    /** 某桶的在库数量（只认可用量里的 quantity 列，不做跨仓汇总） */
    private BigDecimal qty(String batchNo) {
        List<BigDecimal> list = jdbc.query(
                "SELECT COALESCE(SUM(quantity), 0) FROM inv_stock WHERE batch_no = ? AND deleted = FALSE",
                (rs, i) -> rs.getBigDecimal(1), batchNo);
        return list.isEmpty() || list.get(0) == null ? BigDecimal.ZERO : list.get(0);
    }

    private BigDecimal qtyOf(Long materialId, String batchNo) {
        List<BigDecimal> list = jdbc.query(
                "SELECT COALESCE(SUM(quantity), 0) FROM inv_stock "
                        + "WHERE material_id = ? AND batch_no = ? AND deleted = FALSE",
                (rs, i) -> rs.getBigDecimal(1), materialId, batchNo);
        return list.isEmpty() || list.get(0) == null ? BigDecimal.ZERO : list.get(0);
    }

    private BigDecimal qtyIn(Long warehouseId, String batchNo) {
        InvStock stock = inventoryService.getStock(SERIAL_MAT, warehouseId, batchNo);
        return stock == null || stock.getQuantity() == null ? BigDecimal.ZERO : stock.getQuantity();
    }

    /** 金额/数量一律按数值比较：BigDecimal 的 equals 会连 scale 一起比（0 与 0.0000 不相等） */
    private void assertDecimal(String expected, BigDecimal actual) {
        assertDecimal(expected, actual, "");
    }

    private void assertDecimal(String expected, BigDecimal actual, String message) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                (message.isEmpty() ? "" : message + "：") + "期望 " + expected + "，实际 " + actual);
    }

    private BigDecimal totalStock(Long materialId) {
        List<BigDecimal> list = jdbc.query(
                "SELECT COALESCE(SUM(quantity), 0) FROM inv_stock WHERE material_id = ? AND deleted = FALSE",
                (rs, i) -> rs.getBigDecimal(1), materialId);
        return list.isEmpty() || list.get(0) == null ? BigDecimal.ZERO : list.get(0);
    }

    private int countSerials(Long materialId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM base_serial WHERE material_id = ? AND deleted = FALSE",
                Integer.class, materialId);
        return count == null ? 0 : count;
    }

    private void as(Long userId, String permission) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId, null,
                        List.of(new SimpleGrantedAuthority(permission))));
    }

    private void seedBaseData() {
        if (supplierMapper.selectById(SUPPLIER) == null) {
            BaseSupplier supplier = new BaseSupplier();
            supplier.setId(SUPPLIER);
            supplier.setCode("SN-SUP");
            supplier.setName("序列号测试供应商");
            supplier.setStatus("ENABLED");
            supplier.setDeleted(false);
            supplierMapper.insert(supplier);
        }
        if (customerMapper.selectById(CUSTOMER) == null) {
            BaseCustomer customer = new BaseCustomer();
            customer.setId(CUSTOMER);
            customer.setCode("SN-CUS");
            customer.setName(CUSTOMER_NAME);
            customer.setStatus("ENABLED");
            customer.setDeleted(false);
            // 额度类校验：给足额度并放行，序列号用例不关心信用
            customer.setCreditLimit(new BigDecimal("1000000"));
            // 只能是 WARN / BLOCK（V55 的 ck_base_customer_credit_check），WARN = 超额只提示放行
            customer.setCreditCheck("WARN");
            customerMapper.insert(customer);
        }
        material(SERIAL_MAT, "SN-MAT", "序列号原料", "SERIAL");
        material(SERIAL_FG, "SN-FG", "序列号成品", "SERIAL");
        material(LOT_MAT, "SN-LOT", "批次物料", "LOT");
        material(NONE_MAT, "SN-NONE", "普通物料", "NONE");
        warehouse(WH1, "SN-WH1", "序列号测试仓一");
        warehouse(WH2, "SN-WH2", WH2_NAME);
    }

    private void material(Long id, String code, String name, String tracking) {
        BaseMaterial material = new BaseMaterial();
        material.setId(id);
        material.setCode(code);
        material.setName(name);
        material.setUnit("PCS");
        material.setStatus("ENABLED");
        material.setTracking(tracking);
        material.setDeleted(false);
        materialMapper.insert(material);
    }

    private void warehouse(Long id, String code, String name) {
        BaseWarehouse warehouse = new BaseWarehouse();
        warehouse.setId(id);
        warehouse.setCode(code);
        warehouse.setName(name);
        warehouse.setStatus("ENABLED");
        warehouse.setDeleted(false);
        warehouseMapper.insert(warehouse);
    }
}
