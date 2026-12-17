package com.yichen;

import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.dto.CheckRequest;
import com.yichen.inventory.dto.IssueResult;
import com.yichen.inventory.dto.TransferRequest;
import com.yichen.inventory.entity.InvCheck;
import com.yichen.inventory.entity.InvStock;
import com.yichen.inventory.entity.InvTransfer;
import com.yichen.inventory.service.InvCheckService;
import com.yichen.inventory.service.InvTransferService;
import com.yichen.inventory.service.InventoryService;
import com.yichen.openapi.dto.StockWriteRequest;
import com.yichen.openapi.dto.StockWriteResponse;
import com.yichen.openapi.service.OpenApiWriteService;
import com.yichen.sales.dto.DeliveryRequest;
import com.yichen.sales.dto.SalesOrderRequest;
import com.yichen.sales.entity.SalesDelivery;
import com.yichen.sales.entity.SalesOrder;
import com.yichen.sales.entity.SalesOrderItem;
import com.yichen.sales.mapper.SalesOrderItemMapper;
import com.yichen.sales.service.SalesDeliveryService;
import com.yichen.sales.service.SalesOrderService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 出库按批（M16-B）：指定批次只扣该批，未指定批次跨批自动分配（DEFAULT 优先 → 建账最早 → id）。
 *
 * <p>核心不变量：<b>一次出库横跨多批时，成本必须按批分别结转</b>，不能用「最近一条流水」的单价
 * 冒充整单成本；批次分配结果要能被追溯（明细回写批次、流水逐批记账）。
 */
class BatchOutboundTest extends PostgresIntegrationTest {

    private static final Long CUSTOMER = 881001L;
    private static final Long MATERIAL = 881002L;
    private static final Long WAREHOUSE = 881003L;
    private static final Long WAREHOUSE_TARGET = 881004L;
    private static final String APP_KEY = "ak_batch_out_test";
    private static final String HASH = "hash-batch-out";

    private static final String B1 = "OUT-2026-001";
    private static final String B2 = "OUT-2026-002";

    @Autowired private InventoryService inventoryService;
    @Autowired private InvTransferService transferService;
    @Autowired private InvCheckService checkService;
    @Autowired private OpenApiWriteService writeService;
    @Autowired private SalesOrderService salesOrderService;
    @Autowired private SalesDeliveryService deliveryService;
    @Autowired private SalesOrderItemMapper salesOrderItemMapper;

    @Autowired private BaseCustomerMapper customerMapper;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("DELETE FROM sales_delivery_item WHERE delivery_id IN "
                + "(SELECT id FROM sales_delivery WHERE customer_id = ?)", CUSTOMER);
        jdbc.update("DELETE FROM sales_delivery WHERE customer_id = ?", CUSTOMER);
        jdbc.update("DELETE FROM sales_order_item WHERE order_id IN "
                + "(SELECT id FROM sales_order WHERE customer_id = ?)", CUSTOMER);
        jdbc.update("DELETE FROM sales_order WHERE customer_id = ?", CUSTOMER);
        jdbc.update("DELETE FROM inv_check_item WHERE check_id IN "
                + "(SELECT id FROM inv_check WHERE warehouse_id IN (?, ?))", WAREHOUSE, WAREHOUSE_TARGET);
        jdbc.update("DELETE FROM inv_check WHERE warehouse_id IN (?, ?)", WAREHOUSE, WAREHOUSE_TARGET);
        jdbc.update("DELETE FROM inv_transfer_item WHERE transfer_id IN "
                + "(SELECT id FROM inv_transfer WHERE from_warehouse_id = ? OR to_warehouse_id = ?)",
                WAREHOUSE, WAREHOUSE_TARGET);
        jdbc.update("DELETE FROM inv_transfer WHERE from_warehouse_id = ? OR to_warehouse_id = ?",
                WAREHOUSE, WAREHOUSE_TARGET);
        jdbc.update("DELETE FROM inv_transaction WHERE material_id = ?", MATERIAL);
        jdbc.update("DELETE FROM inv_stock WHERE material_id = ?", MATERIAL);
        jdbc.update("DELETE FROM inv_stock_daily WHERE material_id = ?", MATERIAL);
        seedBaseData();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ------------------------------------------------------------ 库存服务：分配策略

    @Test
    @DisplayName("指定批次出库：只扣该批，其它批次分文不动")
    void issueSpecifiedBatchOnly() {
        inbound(B1, "10", "5");
        inbound(B2, "10", "7");

        IssueResult result = inventoryService.issue(MATERIAL, WAREHOUSE, B2, new BigDecimal("4"),
                "MES_OUT", "BATCH_OUT", 1L, "BO-SPEC");

        assertEquals(0, new BigDecimal("4").compareTo(result.getTotalQty()));
        assertEquals(0, new BigDecimal("28").compareTo(result.getTotalCostAmount()), "4 × 7 = 28");
        assertEquals(B2, result.batchNos());

        assertEquals(0, new BigDecimal("6").compareTo(inventoryService.getStock(MATERIAL, WAREHOUSE, B2).getQuantity()));
        assertEquals(0, new BigDecimal("10").compareTo(inventoryService.getStock(MATERIAL, WAREHOUSE, B1).getQuantity()),
                "指定批次出库不能碰到别的批次");
    }

    @Test
    @DisplayName("未指定批次：DEFAULT 优先，其次建账最早的批次（FIFO）")
    void issueFifoDefaultFirst() {
        inbound(B1, "10", "5");
        inbound(B2, "10", "7");
        inbound(null, "3", "4"); // DEFAULT 桶，建账最晚但优先级最高

        IssueResult result = inventoryService.issue(MATERIAL, WAREHOUSE, null, new BigDecimal("5"),
                "MES_OUT", "BATCH_OUT", 2L, "BO-FIFO");

        assertEquals(2, result.getAllocations().size());
        assertEquals(InventoryService.BATCH_DEFAULT, result.getAllocations().get(0).getBatchNo());
        assertEquals(0, new BigDecimal("3").compareTo(result.getAllocations().get(0).getQty()));
        assertEquals(B1, result.getAllocations().get(1).getBatchNo());
        assertEquals(0, new BigDecimal("2").compareTo(result.getAllocations().get(1).getQty()));
        // 3×4 + 2×5 = 22
        assertEquals(0, new BigDecimal("22").compareTo(result.getTotalCostAmount()));
        assertEquals(0, BigDecimal.ZERO.compareTo(
                inventoryService.getStock(MATERIAL, WAREHOUSE).getQuantity()), "DEFAULT 桶应被扣空");
    }

    @Test
    @DisplayName("跨批出库：每批一条流水，各按批成本，总额为加权结果")
    void issueAcrossBatchesWritesFlowsPerBatch() {
        inbound(B1, "10", "5");
        inbound(B2, "10", "7");

        IssueResult result = inventoryService.issue(MATERIAL, WAREHOUSE, null, new BigDecimal("15"),
                "MES_OUT", "BATCH_OUT", 3L, "BO-CROSS");

        assertEquals(0, new BigDecimal("15").compareTo(result.getTotalQty()));
        // 10×5 + 5×7 = 85；若按「最近一条价」算会得 105
        assertEquals(0, new BigDecimal("85").compareTo(result.getTotalCostAmount()));
        assertEquals("OUT-2026-001,OUT-2026-002", result.batchNos());
        assertEquals(0, new BigDecimal("85").divide(new BigDecimal("15"), 4, java.math.RoundingMode.HALF_UP)
                .compareTo(result.averageUnitCost()));

        Integer flows = jdbc.queryForObject("SELECT COUNT(*) FROM inv_transaction "
                + "WHERE material_id = ? AND trans_type = 'MES_OUT' AND biz_no = 'BO-CROSS'", Integer.class, MATERIAL);
        assertEquals(2, flows, "跨两个批次应写两条流水，否则批次成本无法逐批回溯");
    }

    @Test
    @DisplayName("跨批总量不足：报 30001 且整单回滚，各批余量不变")
    void issueInsufficientRollsBack() {
        inbound(B1, "2", "5");
        inbound(B2, "1", "7");

        BusinessException e = assertThrows(BusinessException.class,
                () -> inventoryService.issue(MATERIAL, WAREHOUSE, null, new BigDecimal("5"),
                        "MES_OUT", "BATCH_OUT", 4L, "BO-SHORT"));
        assertEquals(30001, e.getCode());
        assertTrue(e.getMessage().contains("批次"), "文案应提示按批次看余量，实际：" + e.getMessage());

        assertEquals(0, new BigDecimal("2").compareTo(inventoryService.getStock(MATERIAL, WAREHOUSE, B1).getQuantity()));
        assertEquals(0, new BigDecimal("1").compareTo(inventoryService.getStock(MATERIAL, WAREHOUSE, B2).getQuantity()));
    }

    // ------------------------------------------------------------ 开放平台出库

    @Test
    @DisplayName("开放平台出库：不传批次按 FIFO 分配，响应回传实际批次")
    void openApiOutboundReturnsBatches() {
        inbound(B1, "10", "5");
        inbound(B2, "10", "7");

        StockWriteRequest req = new StockWriteRequest();
        req.setIdempotencyKey("BO-API-1");
        req.setMaterialId(MATERIAL);
        req.setWarehouseId(WAREHOUSE);
        req.setQuantity(new BigDecimal("12"));
        req.setExternalNo("WO-OUT-1");
        StockWriteResponse resp = writeService.write(APP_KEY, OpenApiWriteService.API_OUTBOUND, req, HASH + "-1");

        assertEquals("OUT-2026-001,OUT-2026-002", resp.getBatchNos());
        assertEquals(0, new BigDecimal("8").compareTo(inventoryService.getStock(MATERIAL, WAREHOUSE, B2).getQuantity()));
        // 「变动后结存」是该物料在该仓的总量，不是最后一批的余量
        assertEquals(0, new BigDecimal("8").compareTo(resp.getBalanceQty()));
    }

    // ------------------------------------------------------------ 调拨

    @Test
    @DisplayName("调拨指定批次：目标仓同批次一行，结转价按源批成本")
    void transferKeepsBatch() {
        inbound(B2, "6", "7");

        InvTransfer transfer = newTransfer(B2, "4");
        transferService.approve(transfer.getId());

        InvStock target = inventoryService.getStock(MATERIAL, WAREHOUSE_TARGET, B2);
        assertNotNull(target, "批次要跟着货走，不能落到目标仓的 DEFAULT 桶");
        assertEquals(0, new BigDecimal("4").compareTo(target.getQuantity()));
        assertEquals(0, new BigDecimal("7").compareTo(target.getCostPrice()));
        assertNull(inventoryService.getStock(MATERIAL, WAREHOUSE_TARGET));

        assertEquals(0, new BigDecimal("2").compareTo(inventoryService.getStock(MATERIAL, WAREHOUSE, B2).getQuantity()));
        // 明细回写实际批次与加权价，便于打印与对账
        assertEquals("OUT-2026-002", jdbc.queryForObject(
                "SELECT batch_no FROM inv_transfer_item WHERE transfer_id = ?", String.class, transfer.getId()));
    }

    @Test
    @DisplayName("调拨未指定批次：跨批分配后目标仓出现多批行，各按源批成本入账")
    void transferAutoAllocatesAcrossBatches() {
        inbound(B1, "10", "5");
        inbound(B2, "10", "7");

        InvTransfer transfer = newTransfer(null, "15");
        transferService.approve(transfer.getId());

        assertEquals(0, new BigDecimal("10").compareTo(
                inventoryService.getStock(MATERIAL, WAREHOUSE_TARGET, B1).getQuantity()));
        assertEquals(0, new BigDecimal("5").compareTo(
                inventoryService.getStock(MATERIAL, WAREHOUSE_TARGET, B2).getQuantity()));
        // 目标仓各批成本应等于源批成本，不能被 15 件的混合均价 6.33 抹平
        assertEquals(0, new BigDecimal("5").compareTo(
                inventoryService.getStock(MATERIAL, WAREHOUSE_TARGET, B1).getCostPrice()));
        assertEquals(0, new BigDecimal("7").compareTo(
                inventoryService.getStock(MATERIAL, WAREHOUSE_TARGET, B2).getCostPrice()));

        assertEquals("OUT-2026-001,OUT-2026-002", jdbc.queryForObject(
                "SELECT batch_no FROM inv_transfer_item WHERE transfer_id = ?", String.class, transfer.getId()));
        assertEquals(0, new BigDecimal("5.6667").compareTo(new BigDecimal(jdbc.queryForObject(
                "SELECT price FROM inv_transfer_item WHERE transfer_id = ?", BigDecimal.class,
                transfer.getId()).toPlainString())));
    }

    // ------------------------------------------------------------ 盘点

    @Test
    @DisplayName("盘点：有真实批次时未指定批次报 10001；指定批次后按批快照并修正差异")
    void checkRequiresBatchThenAdjustsBatch() {
        inbound(B1, "10", "5");

        CheckRequest bad = new CheckRequest();
        bad.setWarehouseId(WAREHOUSE);
        bad.setCheckDate(LocalDate.now());
        CheckRequest.Item badItem = new CheckRequest.Item();
        badItem.setMaterialId(MATERIAL);
        badItem.setRealQty(new BigDecimal("9"));
        bad.setItems(List.of(badItem));
        BusinessException e = assertThrows(BusinessException.class, () -> checkService.create(bad));
        assertEquals(10001, e.getCode());
        assertTrue(e.getMessage().contains("批次"), "应提示必须指定批次，实际：" + e.getMessage());

        CheckRequest ok = new CheckRequest();
        ok.setWarehouseId(WAREHOUSE);
        ok.setCheckDate(LocalDate.now());
        CheckRequest.Item okItem = new CheckRequest.Item();
        okItem.setMaterialId(MATERIAL);
        okItem.setBatchNo(B1);
        okItem.setRealQty(new BigDecimal("9"));
        ok.setItems(List.of(okItem));
        InvCheck check = checkService.create(ok);
        checkService.approve(check.getId());

        assertEquals(0, new BigDecimal("9").compareTo(inventoryService.getStock(MATERIAL, WAREHOUSE, B1).getQuantity()),
                "盘亏 1 件应只修正该批次");
        assertEquals(0, new BigDecimal("-1").compareTo(jdbc.queryForObject(
                "SELECT diff_qty FROM inv_check_item WHERE check_id = ?", BigDecimal.class, check.getId())));
        assertEquals(B1, jdbc.queryForObject(
                "SELECT batch_no FROM inv_check_item WHERE check_id = ?", String.class, check.getId()));
    }

    @Test
    @DisplayName("盘点：DEFAULT 行被扣空仍不能按默认桶盘（否则账面 0 会整批盘盈）")
    void checkRejectsDefaultEvenIfDefaultRowExists() {
        inbound(B1, "10", "5");
        inbound(null, "2", "4");
        inventoryService.issue(MATERIAL, WAREHOUSE, InventoryService.BATCH_DEFAULT, new BigDecimal("2"),
                "CHECK_OUT", "BATCH_OUT", 5L, "BO-CLEAR-DEFAULT");
        assertNotNull(inventoryService.getStock(MATERIAL, WAREHOUSE), "DEFAULT 行仍存在（余量为 0）");

        CheckRequest req = new CheckRequest();
        req.setWarehouseId(WAREHOUSE);
        req.setCheckDate(LocalDate.now());
        CheckRequest.Item item = new CheckRequest.Item();
        item.setMaterialId(MATERIAL);
        item.setRealQty(new BigDecimal("9"));
        req.setItems(List.of(item));

        BusinessException e = assertThrows(BusinessException.class, () -> checkService.create(req));
        assertEquals(10001, e.getCode(), "有没有真实批次才是判据，不能看 DEFAULT 行在不在");
    }

    // ------------------------------------------------------------ 销售出库

    @Test
    @DisplayName("销售出库未指定批次：FIFO 扣减、明细回写批次、成本分录等于分配总额")
    void salesDeliveryAutoIssue() {
        inbound(B1, "10", "5");
        inbound(B2, "10", "7");

        SalesOrder order = approvedOrder("15");
        SalesDelivery delivery = newDelivery(order, "15");

        assertEquals("OUT-2026-001,OUT-2026-002", jdbc.queryForObject(
                "SELECT batch_no FROM sales_delivery_item WHERE delivery_id = ?", String.class, delivery.getId()),
                "审核后要能看出实际出了哪几批");
        assertEquals(0, new BigDecimal("5").compareTo(inventoryService.getStock(MATERIAL, WAREHOUSE, B2).getQuantity()));

        // 成本凭证贷方（库存商品 1405）= 10×5 + 5×7 = 85
        BigDecimal credited = jdbc.queryForObject(
                "SELECT COALESCE(SUM(l.credit_amount),0) FROM fin_voucher_line l "
                        + "JOIN fin_voucher v ON v.id = l.voucher_id "
                        + "WHERE l.subject_code = '1405' AND v.biz_id = ?", BigDecimal.class, delivery.getId());
        assertEquals(0, new BigDecimal("85").compareTo(credited), "跨批出库成本必须是各批金额之和");
    }

    // ------------------------------------------------------------ 辅助

    private void inbound(String batch, String qty, String price) {
        inventoryService.increase(MATERIAL, WAREHOUSE, batch, new BigDecimal(qty), new BigDecimal(price),
                "PUR_IN", "BATCH-OUT", 1L, "BO-IN-" + batch + "-" + qty + "-" + price);
    }

    private InvTransfer newTransfer(String batch, String qty) {
        TransferRequest req = new TransferRequest();
        req.setFromWarehouseId(WAREHOUSE);
        req.setToWarehouseId(WAREHOUSE_TARGET);
        req.setTransferDate(LocalDate.now());
        TransferRequest.Item item = new TransferRequest.Item();
        item.setMaterialId(MATERIAL);
        item.setBatchNo(batch);
        item.setQuantity(new BigDecimal(qty));
        req.setItems(List.of(item));
        return transferService.create(req);
    }

    private SalesOrder approvedOrder(String qty) {
        SalesOrderRequest req = new SalesOrderRequest();
        req.setCustomerId(CUSTOMER);
        req.setOrderDate(LocalDate.now());
        SalesOrderRequest.Item item = new SalesOrderRequest.Item();
        item.setMaterialId(MATERIAL);
        item.setQuantity(new BigDecimal(qty));
        item.setPrice(new BigDecimal("10"));
        req.setItems(List.of(item));
        SalesOrder order = salesOrderService.create(req);
        salesOrderService.submit(order.getId());
        salesOrderService.approve(order.getId());
        return salesOrderService.detail(order.getId()).getOrder();
    }

    private SalesDelivery newDelivery(SalesOrder order, String qty) {
        SalesOrderItem orderItem = salesOrderItemMapper.selectList(
                        new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<SalesOrderItem>()
                                .eq(SalesOrderItem::getOrderId, order.getId()))
                .get(0);
        DeliveryRequest req = new DeliveryRequest();
        req.setOrderId(order.getId());
        req.setWarehouseId(WAREHOUSE);
        req.setDeliveryDate(LocalDate.now());
        DeliveryRequest.Item item = new DeliveryRequest.Item();
        item.setOrderItemId(orderItem.getId());
        item.setQuantity(new BigDecimal(qty));
        req.setItems(List.of(item));
        SalesDelivery delivery = deliveryService.create(req);
        deliveryService.approve(delivery.getId());
        return delivery;
    }

    private void seedBaseData() {
        if (customerMapper.selectById(CUSTOMER) == null) {
            BaseCustomer customer = new BaseCustomer();
            customer.setId(CUSTOMER);
            customer.setCode("BO-CUS");
            customer.setName("出库批次测试客户");
            customer.setStatus("ENABLED");
            customer.setDeleted(false);
            customerMapper.insert(customer);
        }
        if (materialMapper.selectById(MATERIAL) == null) {
            BaseMaterial material = new BaseMaterial();
            material.setId(MATERIAL);
            material.setCode("BO-MAT");
            material.setName("出库批次测试物料");
            material.setUnit("PCS");
            material.setStatus("ENABLED");
            material.setDeleted(false);
            materialMapper.insert(material);
        }
        for (Long id : List.of(WAREHOUSE, WAREHOUSE_TARGET)) {
            if (warehouseMapper.selectById(id) == null) {
                BaseWarehouse warehouse = new BaseWarehouse();
                warehouse.setId(id);
                warehouse.setCode("BO-WH-" + id);
                warehouse.setName("出库批次测试仓" + id);
                warehouse.setStatus("ENABLED");
                warehouse.setDeleted(false);
                warehouseMapper.insert(warehouse);
            }
        }
    }
}
