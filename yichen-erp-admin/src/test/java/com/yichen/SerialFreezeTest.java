package com.yichen;

import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSerial;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSerialMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.base.service.SerialService;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.framework.config.TenantContext;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 序列号冻结生效（M68，{@code docs/serial-freeze-design.md}）。
 *
 * <p>锁的是「冻结不是一个标签」这条不变量：<b>出库公共闸</b>（{@code assertSerialOutbound}）
 * 与<b>账实修正</b>（{@code doAdjustQty}）两条路都必须拒绝 FROZEN 的件；而入库与客户退回必须放行
 * （东西确实回来了，拒收只会让账实脱节）。</p>
 *
 * <p>用例刻意覆盖四条业务线（销售、委外、采购退货、调拨）+ 盘点，用来证明守卫挂在库存层公共闸上，
 * 而不是某个单据服务里——挂在服务层就必然漏掉另一条线。</p>
 */
class SerialFreezeTest extends PostgresIntegrationTest {

    private static final Long SUPPLIER = 881101L;
    private static final Long CUSTOMER = 881102L;
    private static final Long WH1 = 881103L;
    /** 按序列号管理的物料 */
    private static final Long SERIAL_MAT = 881104L;

    @Autowired private InventoryService inventoryService;
    @Autowired private SerialService serialService;
    @Autowired private PurchaseOrderService purchaseOrderService;
    @Autowired private PurchaseReceiveService purchaseReceiveService;
    @Autowired private PurchaseReturnService purchaseReturnService;
    @Autowired private SalesOrderService salesOrderService;
    @Autowired private SalesDeliveryService salesDeliveryService;
    @Autowired private SalesReturnService salesReturnService;

    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseSerialMapper serialMapper;
    @Autowired private BaseSupplierMapper supplierMapper;
    @Autowired private BaseCustomerMapper customerMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(1L, null, List.of(
                        new SimpleGrantedAuthority("sales:order"),
                        new SimpleGrantedAuthority("sales:order:audit"),
                        new SimpleGrantedAuthority("sales:delivery"),
                        new SimpleGrantedAuthority("sales:delivery:audit"),
                        new SimpleGrantedAuthority("sales:return"),
                        new SimpleGrantedAuthority("sales:return:audit"),
                        new SimpleGrantedAuthority("purchase:order"),
                        new SimpleGrantedAuthority("purchase:order:audit"),
                        new SimpleGrantedAuthority("purchase:receive"),
                        new SimpleGrantedAuthority("purchase:receive:audit"),
                        new SimpleGrantedAuthority("purchase:return"),
                        new SimpleGrantedAuthority("purchase:return:audit"),
                        new SimpleGrantedAuthority("base:serial"))));
        seedBaseData();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- 状态与留痕（例 1~3）

    @Test
    @DisplayName("1 冻结必须填原因：空白 10001，档案状态不变")
    void freezeRequiresReason() {
        Long id = receiveAndGetSerialId("SN-FZ-A").getId();

        BusinessException ex = assertThrows(BusinessException.class,
                () -> serialService.changeStatus(id, "FROZEN", "  "));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("原因"), ex.getMessage());
        assertEquals("ACTIVE", serialMapper.selectById(id).getStatus(), "被拒后不能半冻");
    }

    @Test
    @DisplayName("2 冻结成功：status/reason/时间三列都落库")
    void freezeWritesReasonAndTime() {
        Long id = receiveAndGetSerialId("SN-FZ-B").getId();

        BaseSerial frozen = serialService.changeStatus(id, "FROZEN", "客户投诉异响，待判定");
        assertEquals("FROZEN", frozen.getStatus());
        assertEquals("客户投诉异响，待判定", frozen.getStatusReason());
        assertNotNull(frozen.getStatusChangedAt(), "状态变更时间必须落库，否则报错文案只能写「未知时间」");
    }

    @Test
    @DisplayName("3 解冻：状态回 ACTIVE、原因清空（不是留着冻结理由）、能再次出库")
    void unfreezeClearsReason() {
        Long id = receiveAndGetSerialId("SN-FZ-C").getId();
        serialService.changeStatus(id, "FROZEN", "待检验");

        BaseSerial active = serialService.changeStatus(id, "ACTIVE", null);
        assertEquals("ACTIVE", active.getStatus());
        assertNull(active.getStatusReason(), "解冻后必须清掉冻结原因，否则下次误读成「现在还被冻着」");

        // 解冻后可以正常出库（闭环：冻结不是永久废掉这件）
        deliver(SERIAL_MAT, "1", "SN-FZ-C", "10");
        assertDecimal("0", qtyOf("SN-FZ-C"));
    }

    // ---------------------------------------------------------------- 出库五条路径（例 4~8）

    @Test
    @DisplayName("4 冻结件销售出库：30006，库存与流水一条不动")
    void frozenBlocksSalesDelivery() {
        Long id = receiveAndGetSerialId("SN-FZ-D").getId();
        serialService.changeStatus(id, "FROZEN", "质量待判定");
        int before = txCount();

        BusinessException ex = assertThrows(BusinessException.class,
                () -> deliver(SERIAL_MAT, "1", "SN-FZ-D", "10"));
        assertEquals(ErrorCode.SERIAL_FROZEN.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("SN-FZ-D"), "报错必须点名是哪一个号：" + ex.getMessage());
        assertTrue(ex.getMessage().contains("质量待判定"), "报错必须带冻结原因：" + ex.getMessage());
        assertDecimal("1", qtyOf("SN-FZ-D"), "拒绝必须是整单回滚，货还在库里");
        assertEquals(before, txCount(), "被拒时不能留下流水");
    }

    @Test
    @DisplayName("5 冻结件委外发料：30006（守卫在库存公共闸，不在单个单据服务里）")
    void frozenBlocksSubcontractIssue() {
        Long id = receiveAndGetSerialId("SN-FZ-E").getId();
        serialService.changeStatus(id, "FROZEN", "外协前复检未过");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> inventoryService.issueForLine(SERIAL_MAT, WH1, null, "SN-FZ-E", BigDecimal.ONE,
                        "SUBCON_OUT", "SUBCONTRACT_ISSUE", 9001L, "SC-FZ-1", null));
        assertEquals(ErrorCode.SERIAL_FROZEN.getCode(), ex.getCode());
        assertDecimal("1", qtyOf("SN-FZ-E"));
    }

    @Test
    @DisplayName("6 冻结件采购退货：放行（M70 起退供应商=正规出口；改前是 30006）")
    void frozenBlocksPurchaseReturn() {
        PurchaseReceive receive = receive(SERIAL_MAT, "1", "SN-FZ-F");
        Long receiveItemId = jdbc.queryForObject(
                "SELECT id FROM purchase_receive_item WHERE receive_id = ? ORDER BY id LIMIT 1",
                Long.class, receive.getId());
        serialService.changeStatus(serialId("SN-FZ-F"), "FROZEN", "来料不合格待退");

        ReturnCreateRequest req = new ReturnCreateRequest();
        req.setSupplierId(SUPPLIER);
        req.setWarehouseId(WH1);
        req.setReturnDate(LocalDate.now());
        req.setReturnReason("QUALITY");
        ReturnCreateRequest.Item item = new ReturnCreateRequest.Item();
        item.setReceiveItemId(receiveItemId);
        item.setQuantity(BigDecimal.ONE);
        item.setSerialNos("SN-FZ-F");
        req.setItems(new ArrayList<>(List.of(item)));
        PurchaseReturn ret = purchaseReturnService.create(req);

        // M70 起语义改了：退供应商是冻结件的「正规出口」之一（与报废并列），不再拦。
        // 拦的是销售出库、领料、调拨这类「继续往生产/客户手里走」的动作。
        purchaseReturnService.approve(ret.getId());

        assertDecimal("0", qtyOf("SN-FZ-F"), "退货成功，库存归零");
        assertEquals("FROZEN", serialMapper.selectById(serialId("SN-FZ-F")).getStatus(),
                "退货不改档案状态：货走了但结论还是不合格");
    }

    @Test
    @DisplayName("7 冻结件调拨出库：30006（调拨不经过任何单据审批，也必须拦住）")
    void frozenBlocksTransferOut() {
        Long id = receiveAndGetSerialId("SN-FZ-G").getId();
        serialService.changeStatus(id, "FROZEN", "仓储冻结待盘");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> inventoryService.issue(SERIAL_MAT, WH1, "SN-FZ-G", BigDecimal.ONE,
                        "TRANSFER_OUT", "INV_TRANSFER", 9002L, "TR-FZ-1"));
        assertEquals(ErrorCode.SERIAL_FROZEN.getCode(), ex.getCode());
        assertDecimal("1", qtyOf("SN-FZ-G"));
    }

    @Test
    @DisplayName("8 冻结件盘亏：30006（走 doAdjustQty，不经 assertSerialOutbound）")
    void frozenBlocksCheckLoss() {
        Long id = receiveAndGetSerialId("SN-FZ-H").getId();
        serialService.changeStatus(id, "FROZEN", "封存待检");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> inventoryService.adjustQtyTx(SERIAL_MAT, WH1, "SN-FZ-H", new BigDecimal("-1"),
                        new BigDecimal("10"), "CHECK_OUT", "INV_CHECK", 9003L, "CK-FZ-1"));
        assertEquals(ErrorCode.SERIAL_FROZEN.getCode(), ex.getCode());
        assertDecimal("1", qtyOf("SN-FZ-H"), "盘亏被拒后账面不能少");
    }

    // ---------------------------------------------------------------- 放行侧（例 9~10）

    @Test
    @DisplayName("9 客户退回已成冻的机器：允许回库，回库后仍是冻结态")
    void frozenAllowsSalesReturn() {
        receive(SERIAL_MAT, "1", "SN-FZ-I");
        Long delivery = deliver(SERIAL_MAT, "1", "SN-FZ-I", "20");
        assertEquals(0, qtyOf("SN-FZ-I").intValue());
        // 客户反馈问题后先把档案冻结（这件已经在客户手上，冻结是「不许再往外发」）
        serialService.changeStatus(serialId("SN-FZ-I"), "FROZEN", "客户反馈故障待判");

        SalesReturnCreateRequest req = new SalesReturnCreateRequest();
        req.setDeliveryId(delivery);
        req.setReturnDate(LocalDate.now());
        req.setReturnReason("QUALITY");
        SalesReturnCreateRequest.Item item = new SalesReturnCreateRequest.Item();
        item.setDeliveryItemId(deliveryItemId(delivery));
        item.setQuantity(BigDecimal.ONE);
        item.setSerialNos("SN-FZ-I");
        req.setItems(new ArrayList<>(List.of(item)));
        SalesReturn ret = salesReturnService.create(req);
        salesReturnService.approve(ret.getId());

        assertDecimal("1", qtyOf("SN-FZ-I"), "退货回库必须放行——货已经在客户手上，拒收只会让账实脱节");
        assertEquals("FROZEN", serialMapper.selectById(serialId("SN-FZ-I")).getStatus(), "回库不改冻结判定");
    }

    @Test
    @DisplayName("10 选号接口不含冻结件：单据行选择器与 MES 选号口都不给选")
    void frozenExcludedFromPickers() {
        receive(SERIAL_MAT, "2", "SN-FZ-J1,SN-FZ-J2");
        serialService.changeStatus(serialId("SN-FZ-J2"), "FROZEN", "待判定");

        List<String> options = serialService.options(SERIAL_MAT, WH1);
        assertEquals(List.of("SN-FZ-J1"), options, "冻结件不该出现在单据行选择器里");

        List<String> available = serialService.availableForIssue(SERIAL_MAT, WH1, null, 100).stream()
                .map(v -> v.getSerialNo()).toList();
        assertEquals(List.of("SN-FZ-J1"), available, "MES 选号口同样不列冻结件");
    }

    // ---------------------------------------------------------------- 无档案与盘盈（例 11~13）

    @Test
    @DisplayName("11 没有档案的号出库：仍报 30001 库存不足（冻结守卫不抢 M65 的错误码语义）")
    void unknownSerialBlocksIssue() {
        receive(SERIAL_MAT, "1", "SN-FZ-K");
        BusinessException ex = assertThrows(BusinessException.class,
                () -> inventoryService.issue(SERIAL_MAT, WH1, "SN-FZ-NOBODY", BigDecimal.ONE,
                        "SALE_OUT", "SALES_DELIVERY", 9004L, "SD-FZ-X"));
        assertEquals(ErrorCode.STOCK_NOT_ENOUGH.getCode(), ex.getCode(),
                "无档案的号不该由冻结守卫报错——它从没入过库，是「库里没有」而不是「被冻住」");
    }

    @Test
    @DisplayName("12 序列号物料盘亏：传 DEFAULT 报 10001；传无档案的号报 30001")
    void checkLossWithoutSerialRejected() {
        receive(SERIAL_MAT, "1", "SN-FZ-L");
        BusinessException ex = assertThrows(BusinessException.class,
                () -> inventoryService.adjustQtyTx(SERIAL_MAT, WH1, null, new BigDecimal("-1"),
                        new BigDecimal("10"), "CHECK_OUT", "INV_CHECK", 9005L, "CK-FZ-2"));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("逐件指定序列号"), ex.getMessage());

        BusinessException unknown = assertThrows(BusinessException.class,
                () -> inventoryService.adjustQtyTx(SERIAL_MAT, WH1, "SN-FZ-GHOST", new BigDecimal("-1"),
                        new BigDecimal("10"), "CHECK_OUT", "INV_CHECK", 9005L, "CK-FZ-2"));
        assertEquals(ErrorCode.STOCK_NOT_ENOUGH.getCode(), unknown.getCode(),
                "从没入过库的号谈不上盘亏");
    }

    @Test
    @DisplayName("13 盘盈按号：允许入账并自动建档；冻结件盘盈也放行（东西确实多出来了）")
    void checkGainCreatesArchiveEvenWhenFrozen() {
        // 先造一个被冻结的档案，模拟「系统里这件是冻结品，实际盘点发现库里还多一件」
        receive(SERIAL_MAT, "1", "SN-FZ-M0");
        serialService.changeStatus(serialId("SN-FZ-M0"), "FROZEN", "待判定");

        inventoryService.adjustQtyTx(SERIAL_MAT, WH1, "SN-FZ-M0", new BigDecimal("1"),
                new BigDecimal("10"), "CHECK_IN", "INV_CHECK", 9006L, "CK-FZ-3");
        assertDecimal("2", qtyOf("SN-FZ-M0"), "盘盈是入库侧，冻结不挡");
        assertEquals("FROZEN", serialMapper.selectById(serialId("SN-FZ-M0")).getStatus(), "盘盈不能顺手解冻");

        // 完全没档案的号盘盈：允许，但必须建档（否则会造出无档案的库存）
        inventoryService.adjustQtyTx(SERIAL_MAT, WH1, "SN-FZ-M-NEW", new BigDecimal("1"),
                new BigDecimal("10"), "CHECK_IN", "INV_CHECK", 9007L, "CK-FZ-4");
        assertDecimal("1", qtyOf("SN-FZ-M-NEW"));
        assertNotNull(serialId("SN-FZ-M-NEW"), "盘盈必须自动建档");
    }

    // ---------------------------------------------------------------- 收尾校验（例 14）

    @Test
    @DisplayName("14 解冻后竞价链路恢复：出库成功且流水只写一条")
    void unfrozenSerialSellsNormally() {
        Long id = receiveAndGetSerialId("SN-FZ-N").getId();
        serialService.changeStatus(id, "FROZEN", "暂停发货");
        assertThrows(BusinessException.class, () -> deliver(SERIAL_MAT, "1", "SN-FZ-N", "10"));

        serialService.changeStatus(id, "ACTIVE", "判定无问题，放行");
        int before = txCount();
        deliver(SERIAL_MAT, "1", "SN-FZ-N", "10");
        assertDecimal("0", qtyOf("SN-FZ-N"));
        assertEquals(before + 1, txCount(), "一次出库只应写一条流水");
    }

    // ---------------------------------------------------------------- 造数与断言辅助

    /** 采购入库 1 件并返回该件档案 */
    private BaseSerial receiveAndGetSerialId(String serialNo) {
        receive(SERIAL_MAT, "1", serialNo);
        return serialMapper.selectById(serialId(serialNo));
    }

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
        req.setItems(new ArrayList<>(List.of(item)));
        PurchaseReceive receive = purchaseReceiveService.create(req);
        purchaseReceiveService.approve(receive.getId());
        return receive;
    }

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

    private Long serialId(String serialNo) {
        return jdbc.queryForObject(
                "SELECT id FROM base_serial WHERE material_id = ? AND serial_no = ? AND deleted = FALSE",
                Long.class, SERIAL_MAT, serialNo);
    }

    private BigDecimal qtyOf(String batchNo) {
        List<BigDecimal> list = jdbc.query(
                "SELECT COALESCE(SUM(quantity), 0) FROM inv_stock WHERE material_id = ? AND batch_no = ? AND deleted = FALSE",
                (rs, i) -> rs.getBigDecimal(1), SERIAL_MAT, batchNo);
        return list.isEmpty() || list.get(0) == null ? BigDecimal.ZERO : list.get(0);
    }

    private int txCount() {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM inv_transaction WHERE material_id = ? AND deleted = FALSE",
                Integer.class, SERIAL_MAT);
        return count == null ? 0 : count;
    }

    private void assertDecimal(String expected, BigDecimal actual) {
        assertDecimal(expected, actual, "");
    }

    private void assertDecimal(String expected, BigDecimal actual, String message) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                message + "（期望 " + expected + "，实际 " + actual + "）");
    }

    private void seedBaseData() {
        if (supplierMapper.selectById(SUPPLIER) == null) {
            BaseSupplier supplier = new BaseSupplier();
            supplier.setId(SUPPLIER);
            supplier.setCode("FZ-SUP");
            supplier.setName("冻结测试供应商");
            supplier.setStatus("ENABLED");
            supplier.setDeleted(false);
            supplierMapper.insert(supplier);
        }
        if (customerMapper.selectById(CUSTOMER) == null) {
            BaseCustomer customer = new BaseCustomer();
            customer.setId(CUSTOMER);
            customer.setCode("FZ-CUS");
            customer.setName("冻结测试客户");
            customer.setStatus("ENABLED");
            customer.setDeleted(false);
            customer.setCreditLimit(new BigDecimal("1000000"));
            customer.setCreditCheck("WARN");
            customerMapper.insert(customer);
        }
        if (materialMapper.selectById(SERIAL_MAT) == null) {
            BaseMaterial material = new BaseMaterial();
            material.setId(SERIAL_MAT);
            material.setCode("FZ-MAT");
            material.setName("冻结测试整机");
            material.setUnit("PCS");
            material.setStatus("ENABLED");
            material.setTracking("SERIAL");
            material.setDeleted(false);
            materialMapper.insert(material);
        }
        if (warehouseMapper.selectById(WH1) == null) {
            BaseWarehouse warehouse = new BaseWarehouse();
            warehouse.setId(WH1);
            warehouse.setCode("FZ-WH1");
            warehouse.setName("冻结测试仓");
            warehouse.setStatus("ENABLED");
            warehouse.setDeleted(false);
            warehouseMapper.insert(warehouse);
        }
    }
}
