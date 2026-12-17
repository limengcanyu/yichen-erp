package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.dto.StatusTransferRequest;
import com.yichen.inventory.entity.InvStatusTransfer;
import com.yichen.inventory.entity.InvStock;
import com.yichen.inventory.service.InventoryService;
import com.yichen.inventory.service.InvStatusTransferService;
import com.yichen.openapi.dto.QualityReleaseRequest;
import com.yichen.openapi.dto.QualityReleaseResponse;
import com.yichen.openapi.dto.StockWriteRequest;
import com.yichen.openapi.service.OpenApiQualityReleaseService;
import com.yichen.openapi.service.OpenApiWriteService;
import com.yichen.purchase.dto.PurchaseOrderRequest;
import com.yichen.purchase.dto.ReceiveRequest;
import com.yichen.purchase.entity.PurchaseOrder;
import com.yichen.purchase.entity.PurchaseOrderItem;
import com.yichen.purchase.entity.PurchaseReceive;
import com.yichen.purchase.mapper.PurchaseOrderItemMapper;
import com.yichen.purchase.service.PurchaseOrderService;
import com.yichen.purchase.service.PurchaseReceiveService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 批次化库存（M16-A）：入库带批、台账按「物料+仓库+批次」分行、状态转移与放行按批定位。
 *
 * <p>核心不变量：<b>批次之间互不影响</b>——某批次的出入库、状态转移、放行都不能改变别的批次的量；
 * 未指定批次的操作一律落 DEFAULT 桶，保持 M16 之前的行为不变。
 */
class BatchStockTest extends PostgresIntegrationTest {

    private static final Long SUPPLIER = 880901L;
    private static final Long MATERIAL = 880902L;
    private static final Long WAREHOUSE = 880903L;
    private static final String APP_KEY = "ak_batch_test";
    private static final String HASH = "hash-batch";

    private static final String B1 = "B2026-001";
    private static final String B2 = "B2026-002";

    @Autowired private OpenApiWriteService writeService;
    @Autowired private OpenApiQualityReleaseService releaseService;
    @Autowired private InventoryService inventoryService;
    @Autowired private InvStatusTransferService transferService;
    @Autowired private PurchaseOrderService orderService;
    @Autowired private PurchaseReceiveService receiveService;

    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;
    @Autowired private BaseSupplierMapper supplierMapper;
    @Autowired private PurchaseOrderItemMapper orderItemMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("DELETE FROM inv_status_transfer_item WHERE transfer_id IN "
                + "(SELECT id FROM inv_status_transfer WHERE remark LIKE '%批次测试%')");
        jdbc.update("DELETE FROM inv_status_transfer WHERE remark LIKE '%批次测试%'");
        jdbc.update("DELETE FROM inv_transaction WHERE material_id = ?", MATERIAL);
        jdbc.update("DELETE FROM inv_stock WHERE material_id = ?", MATERIAL);
        jdbc.update("DELETE FROM inv_stock_daily WHERE material_id = ?", MATERIAL);
        jdbc.update("DELETE FROM purchase_receive_item WHERE receive_id IN "
                + "(SELECT id FROM purchase_receive WHERE supplier_id = ?)", SUPPLIER);
        jdbc.update("DELETE FROM purchase_receive WHERE supplier_id = ?", SUPPLIER);
        jdbc.update("DELETE FROM purchase_order_item WHERE order_id IN "
                + "(SELECT id FROM purchase_order WHERE supplier_id = ?)", SUPPLIER);
        jdbc.update("DELETE FROM purchase_order WHERE supplier_id = ?", SUPPLIER);

        seedBaseData();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ------------------------------------------------------------ 录入侧

    @Test
    @DisplayName("入库带批：台账新增该批次行，库存流水记下批次")
    void inboundWithBatchCreatesBatchRow() {
        inbound("BT-1", B1, "10", "5", null);

        InvStock stock = inventoryService.getStock(MATERIAL, WAREHOUSE, B1);
        assertNotNull(stock, "应按批次建台账行");
        assertEquals(0, new BigDecimal("10").compareTo(stock.getQuantity()));
        assertEquals(0, new BigDecimal("5").compareTo(stock.getCostPrice()));

        Map<String, Object> flow = jdbc.queryForMap(
                "SELECT batch_no, quantity FROM inv_transaction WHERE material_id = ? ORDER BY id DESC LIMIT 1",
                MATERIAL);
        assertEquals(B1, flow.get("BATCH_NO"), "流水必须带批次，否则批次成本无法回溯");
        assertEquals(0, new BigDecimal("10").compareTo((BigDecimal) flow.get("QUANTITY")));

        // 批次启用后 DEFAULT 桶不应被顺手创建出来
        assertNull(inventoryService.getStock(MATERIAL, WAREHOUSE), "没走 DEFAULT 就不该有 DEFAULT 行");
    }

    @Test
    @DisplayName("多批次共存：按批次查询互不串量，未指定批次仍落 DEFAULT 桶")
    void batchesCoexistIndependently() {
        inbound("BT-2A", B1, "10", "5", null);
        inbound("BT-2B", B2, "4", "8", null);
        inbound("BT-2C", null, "2", "3", null);

        assertEquals(0, new BigDecimal("10").compareTo(inventoryService.getStock(MATERIAL, WAREHOUSE, B1).getQuantity()));
        assertEquals(0, new BigDecimal("4").compareTo(inventoryService.getStock(MATERIAL, WAREHOUSE, B2).getQuantity()));
        assertEquals(0, new BigDecimal("2").compareTo(inventoryService.getStock(MATERIAL, WAREHOUSE).getQuantity()),
                "不传批次 = DEFAULT 桶，与 M16 之前行为一致");

        // 每批次各自维护移动加权成本：相互不稀释
        assertEquals(0, new BigDecimal("5").compareTo(inventoryService.getStock(MATERIAL, WAREHOUSE, B1).getCostPrice()));
        assertEquals(0, new BigDecimal("8").compareTo(inventoryService.getStock(MATERIAL, WAREHOUSE, B2).getCostPrice()));

        Integer rows = jdbc.queryForObject(
                "SELECT COUNT(*) FROM inv_stock WHERE material_id = ?", Integer.class, MATERIAL);
        assertEquals(3, rows, "三个批次桶应各占一行");
    }

    @Test
    @DisplayName("采购入库明细可带批：审核后按明细批次入账")
    void purchaseReceiveCarriesBatch() {
        PurchaseOrder order = newOrder("12", "6");
        orderService.submit(order.getId());
        orderService.approve(order.getId());

        ReceiveRequest req = new ReceiveRequest();
        req.setOrderId(order.getId());
        req.setWarehouseId(WAREHOUSE);
        req.setReceiveDate(LocalDate.now());
        ReceiveRequest.Item item = new ReceiveRequest.Item();
        item.setOrderItemId(firstOrderItem(order.getId()).getId());
        item.setQuantity(new BigDecimal("12"));
        item.setBatchNo(B1);
        req.setItems(List.of(item));
        PurchaseReceive receive = receiveService.create(req);

        // 建单时就把批次规范化落库（空批次的明细不会到审核阶段才发现没批次）
        assertEquals(B1, jdbc.queryForObject(
                "SELECT batch_no FROM purchase_receive_item WHERE receive_id = ?", String.class, receive.getId()));

        receiveService.approve(receive.getId());

        InvStock stock = inventoryService.getStock(MATERIAL, WAREHOUSE, B1);
        assertNotNull(stock);
        assertEquals(0, new BigDecimal("12").compareTo(stock.getQuantity()));
        assertEquals(0, new BigDecimal("6").compareTo(stock.getCostPrice()));
        assertNull(inventoryService.getStock(MATERIAL, WAREHOUSE), "带批入库不应再写 DEFAULT 行");
    }

    @Test
    @DisplayName("批次号超长或空白：空白按 DEFAULT，超 64 字符报 10001")
    void batchNormalization() {
        assertEquals(InventoryService.BATCH_DEFAULT, InventoryService.normalizeBatch(null));
        assertEquals(InventoryService.BATCH_DEFAULT, InventoryService.normalizeBatch("   "));
        assertEquals("B1", InventoryService.normalizeBatch("  B1  "));

        String tooLong = "B".repeat(InventoryService.BATCH_MAX_LENGTH + 1);
        BusinessException e = assertThrows(BusinessException.class,
                () -> InventoryService.normalizeBatch(tooLong));
        assertEquals(10001, e.getCode());
        assertTrue(e.getMessage().contains("64"), "文案应说明上限，实际：" + e.getMessage());
    }

    // ------------------------------------------------------------ 状态转移侧

    @Test
    @DisplayName("状态转移按批次搬：只动目标批次，别的批次原样不动")
    void transferMovesOnlyTargetBatch() {
        inbound("BT-4A", B1, "10", "5", null);
        inbound("BT-4B", B2, "10", "5", null);

        InvStatusTransfer transfer = transfer(InventoryService.STATUS_UNRESTRICTED,
                InventoryService.STATUS_QC, B1, "4");
        transferService.approve(transfer.getId());

        InvStock b1 = inventoryService.getStock(MATERIAL, WAREHOUSE, B1);
        assertEquals(0, new BigDecimal("6").compareTo(b1.getQuantity()), "B1 非限制应剩 6");
        assertEquals(0, new BigDecimal("4").compareTo(b1.getQcQty()), "B1 质检应有 4");
        InvStock b2 = inventoryService.getStock(MATERIAL, WAREHOUSE, B2);
        assertEquals(0, new BigDecimal("10").compareTo(b2.getQuantity()), "B2 不能被牵连");
        assertEquals(0, BigDecimal.ZERO.compareTo(nz(b2.getQcQty())));

        // 明细落批次，流水也带批次（一负一正两条镜像）
        assertEquals(B1, jdbc.queryForObject(
                "SELECT batch_no FROM inv_status_transfer_item WHERE transfer_id = ?", String.class, transfer.getId()));
        Integer flows = jdbc.queryForObject(
                "SELECT COUNT(*) FROM inv_transaction WHERE material_id = ? AND trans_type = 'UN_TO_QC' AND batch_no = ?",
                Integer.class, MATERIAL, B1);
        assertEquals(2, flows);
    }

    @Test
    @DisplayName("转移数量超过该批次余量：30001 且文案点名批次")
    void transferRejectsOverBatchQuantity() {
        inbound("BT-5A", B1, "3", "5", null);
        inbound("BT-5B", B2, "100", "5", null);

        BusinessException e = assertThrows(BusinessException.class,
                () -> transfer(InventoryService.STATUS_UNRESTRICTED, InventoryService.STATUS_QC, B1, "5"));
        assertEquals(30001, e.getCode());
        assertTrue(e.getMessage().contains(B1), "文案要点名批次，实际：" + e.getMessage());
        assertTrue(e.getMessage().contains("只有 3"), "文案要给出该批次余量，实际：" + e.getMessage());
    }

    // ------------------------------------------------------------ 出库与放行侧

    @Test
    @DisplayName("未指定批次出库而 DEFAULT 无货：30001 并提示其它批次尚有可用量")
    void decreaseWithoutBatchHintsBatches() {
        inbound("BT-6", B1, "10", "5", null);

        BusinessException e = assertThrows(BusinessException.class,
                () -> inventoryService.decrease(MATERIAL, WAREHOUSE, new BigDecimal("2"),
                        "SAL_OUT", "SALES_DELIVERY", 1L, "SD-TEST"));
        assertEquals(30001, e.getCode());
        assertTrue(e.getMessage().contains(B1), "文案要指出哪个批次有货，实际：" + e.getMessage());

        // 指定批次就能出
        BigDecimal balance = inventoryService.decrease(MATERIAL, WAREHOUSE, B1, new BigDecimal("2"),
                "SAL_OUT", "SALES_DELIVERY", 1L, "SD-TEST");
        assertEquals(0, new BigDecimal("8").compareTo(balance));
    }

    @Test
    @DisplayName("质检放行按「入库流水上的批次」定位：只放行该批次，同期别的批次保持质检")
    void releaseTargetsInboundBatch() {
        inbound("BT-7A", B1, "10", "5", "UNQUALIFIED", "WO-B1");
        inbound("BT-7B", B2, "3", "5", "UNQUALIFIED", "WO-B2");

        QualityReleaseResponse resp = release("UD-B1", "WO-B1");
        assertFalse(resp.isSkipped());
        assertEquals(0, new BigDecimal("10").compareTo(resp.getQuantity()), "只应搬 B1 的 10 件");
        assertEquals(0, new BigDecimal("10").compareTo(resp.getBalanceQty()));

        InvStock b1 = inventoryService.getStock(MATERIAL, WAREHOUSE, B1);
        assertEquals(0, new BigDecimal("10").compareTo(b1.getQuantity()));
        assertEquals(0, BigDecimal.ZERO.compareTo(nz(b1.getQcQty())));
        InvStock b2 = inventoryService.getStock(MATERIAL, WAREHOUSE, B2);
        assertEquals(0, new BigDecimal("3").compareTo(nz(b2.getQcQty())), "B2 仍应在质检库存");
        assertEquals(0, BigDecimal.ZERO.compareTo(nz(b2.getQuantity())));
    }

    // ------------------------------------------------------------ 辅助

    private void inbound(String idemKey, String batch, String qty, String price, String qualityStatus) {
        inbound(idemKey, batch, qty, price, qualityStatus, "WO-BATCH");
    }

    private void inbound(String idemKey, String batch, String qty, String price,
                         String qualityStatus, String workOrder) {
        StockWriteRequest request = new StockWriteRequest();
        request.setIdempotencyKey(idemKey);
        request.setMaterialId(MATERIAL);
        request.setWarehouseId(WAREHOUSE);
        request.setBatchNo(batch);
        request.setQuantity(new BigDecimal(qty));
        request.setPrice(new BigDecimal(price));
        request.setExternalNo(workOrder);
        request.setQualityStatus(qualityStatus);
        request.setInspectionNo(qualityStatus == null ? null : "FQC-" + workOrder);
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND, request, HASH + "-in-" + idemKey);
    }

    private QualityReleaseResponse release(String idemKey, String workOrder) {
        QualityReleaseRequest request = new QualityReleaseRequest();
        request.setIdempotencyKey(idemKey);
        request.setExternalNo(workOrder);
        request.setInspectionNo("FQC-" + workOrder);
        request.setDecision("PASS");
        return releaseService.release(APP_KEY, request, HASH + "-ud-" + idemKey);
    }

    private InvStatusTransfer transfer(String from, String to, String batch, String qty) {
        StatusTransferRequest req = new StatusTransferRequest();
        req.setFromStatus(from);
        req.setToStatus(to);
        req.setRemark("批次测试");
        StatusTransferRequest.Item item = new StatusTransferRequest.Item();
        item.setMaterialId(MATERIAL);
        item.setWarehouseId(WAREHOUSE);
        item.setBatchNo(batch);
        item.setQuantity(new BigDecimal(qty));
        req.setItems(List.of(item));
        return transferService.create(req);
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

    private PurchaseOrderItem firstOrderItem(Long orderId) {
        return orderItemMapper.selectList(
                        new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<PurchaseOrderItem>()
                                .eq(PurchaseOrderItem::getOrderId, orderId))
                .get(0);
    }

    private void seedBaseData() {
        if (supplierMapper.selectById(SUPPLIER) == null) {
            BaseSupplier supplier = new BaseSupplier();
            supplier.setId(SUPPLIER);
            supplier.setCode("BT-SUP");
            supplier.setName("批次测试供应商");
            supplier.setStatus("ENABLED");
            supplier.setDeleted(false);
            supplierMapper.insert(supplier);
        }
        if (materialMapper.selectById(MATERIAL) == null) {
            BaseMaterial material = new BaseMaterial();
            material.setId(MATERIAL);
            material.setCode("BT-MAT");
            material.setName("批次测试物料");
            material.setUnit("PCS");
            material.setStatus("ENABLED");
            material.setDeleted(false);
            materialMapper.insert(material);
        }
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse warehouse = new BaseWarehouse();
            warehouse.setId(WAREHOUSE);
            warehouse.setCode("BT-WH");
            warehouse.setName("批次测试仓");
            warehouse.setStatus("ENABLED");
            warehouse.setDeleted(false);
            warehouseMapper.insert(warehouse);
        }
    }

    private static BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}
