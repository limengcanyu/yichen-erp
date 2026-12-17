package com.yichen;

import com.yichen.base.entity.BaseBatch;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.base.service.BatchService;
import com.yichen.common.BusinessException;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.dto.BatchInfo;
import com.yichen.inventory.dto.BatchTraceView;
import com.yichen.inventory.dto.BatchView;
import com.yichen.inventory.dto.IssueResult;
import com.yichen.inventory.service.BatchQueryService;
import com.yichen.inventory.service.InventoryService;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 批次档案与效期（M16-C）：入库自动建档、效期推算、过期/冻结守卫、FEFO 顺序、正反向追溯。
 *
 * <p>核心不变量：
 * <ul>
 *   <li>档案是「属性」、台账是「数量」，两套事实不互校；入库失败不因建档失败而回滚</li>
 *   <li>人工维护过的日期不被入库单覆盖（只补空缺）</li>
 *   <li>**已知过期/冻结的批次不能出库**，但自动分配（不知道具体批次）不因过期而拒绝整单</li>
 * </ul>
 */
class BatchMasterTest extends PostgresIntegrationTest {

    private static final Long MATERIAL = 882001L;
    private static final Long WAREHOUSE = 882002L;
    private static final Long SUPPLIER = 882003L;

    private static final String B_EARLY = "BM-EARLY-2026";
    private static final String B_LATE = "BM-LATE-2027";
    private static final String B_EXPIRED = "BM-EXPIRED-2025";
    private static final String B_FROZEN = "BM-FROZEN-2026";

    @Autowired private InventoryService inventoryService;
    @Autowired private BatchService batchService;
    @Autowired private BatchQueryService batchQueryService;
    @Autowired private PurchaseOrderService orderService;
    @Autowired private PurchaseReceiveService receiveService;
    @Autowired private PurchaseOrderItemMapper orderItemMapper;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;
    @Autowired private BaseSupplierMapper supplierMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("DELETE FROM purchase_receive_item WHERE receive_id IN "
                + "(SELECT id FROM purchase_receive WHERE warehouse_id = ?)", WAREHOUSE);
        jdbc.update("DELETE FROM purchase_receive WHERE warehouse_id = ?", WAREHOUSE);
        jdbc.update("DELETE FROM purchase_order_item WHERE order_id IN "
                + "(SELECT id FROM purchase_order WHERE supplier_id = ?)", SUPPLIER);
        jdbc.update("DELETE FROM purchase_order WHERE supplier_id = ?", SUPPLIER);
        jdbc.update("DELETE FROM inv_transaction WHERE material_id = ?", MATERIAL);
        jdbc.update("DELETE FROM inv_stock WHERE material_id = ?", MATERIAL);
        jdbc.update("DELETE FROM inv_stock_daily WHERE material_id = ?", MATERIAL);
        jdbc.update("DELETE FROM base_batch WHERE material_id = ?", MATERIAL);
        seedBaseData();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ------------------------------------------------------------ 建档

    @Test
    @DisplayName("采购入库审核后自动建档：日期、供应商批号、来源单号全部落到档案")
    void purchaseReceiveCreatesArchive() {
        LocalDate production = LocalDate.now().minusDays(10);
        LocalDate expiry = LocalDate.now().plusDays(300);
        PurchaseReceive receive = newReceive("10", B_EARLY, "SUP-B-001", production, expiry);
        receiveService.approve(receive.getId());

        BaseBatch batch = batchService.find(MATERIAL, B_EARLY);
        assertNotNull(batch, "入库带批次必须自动建档");
        assertEquals("PURCHASE", batch.getSourceType());
        assertEquals(receive.getDocNo(), batch.getSourceDocNo(), "档案要能回答「这批货是哪张单收的」");
        assertEquals(production, batch.getProductionDate());
        assertEquals(expiry, batch.getExpiryDate());
        assertEquals("SUP-B-001", batch.getSupplierBatchNo());
        assertEquals("ACTIVE", batch.getStatus());
        assertNotNull(batch.getDocNo(), "档案编号按 BB+日期+序号生成");
    }

    @Test
    @DisplayName("再次入库同一批次：只补空缺，不覆盖人工维护的失效日期")
    void ensureBatchOnlyFillsBlanks() {
        BaseBatch manual = new BaseBatch();
        manual.setMaterialId(MATERIAL);
        manual.setBatchNo(B_LATE);
        manual.setProductionDate(LocalDate.now().minusDays(5));
        manual.setExpiryDate(LocalDate.now().plusDays(600));
        manual.setSupplierBatchNo(null);
        BaseBatch created = batchService.create(manual);

        // 入库单带着「另一个」失效日期与供应商批号进来
        batchService.ensureBatch(MATERIAL, B_LATE, "SUP-LATE-9",
                LocalDate.now().minusDays(5), LocalDate.now().plusDays(30), null, "PURCHASE", "MI-X");

        BaseBatch after = batchService.getById(created.getId());
        assertEquals(manual.getExpiryDate(), after.getExpiryDate(), "人工维护的失效日期不能被入库单覆盖");
        assertEquals("SUP-LATE-9", after.getSupplierBatchNo(), "空缺的供应商批号应当被补上");
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(1) FROM base_batch WHERE material_id = ? AND batch_no = ? AND deleted = false",
                Integer.class, MATERIAL, B_LATE), "同一物料同批次只能有一条档案");
    }

    @Test
    @DisplayName("只给生产日期 + 保质期：失效日期由服务端推算（对标 SAP MHDRZ → VFDAT）")
    void ensureBatchComputesExpiryFromShelfLife() {
        LocalDate production = LocalDate.of(2026, 1, 1);
        batchService.ensureBatch(MATERIAL, "BM-SHELF-365", null, production, null, 365, "PRODUCTION", "WO-9");

        BaseBatch batch = batchService.find(MATERIAL, "BM-SHELF-365");
        assertEquals(production.plusDays(365), batch.getExpiryDate());
        assertEquals(365, batch.getShelfLifeDays());
    }

    @Test
    @DisplayName("调用方不给保质期：从物料主数据取（SAP MHDHB），只给生产日期即可推算失效日期")
    void ensureBatchTakesShelfLifeFromMaterial() {
        BaseMaterial material = materialMapper.selectById(MATERIAL);
        material.setShelfLifeDays(180);
        materialMapper.updateById(material);
        try {
            LocalDate production = LocalDate.of(2026, 6, 1);
            batchService.ensureBatch(MATERIAL, "BM-MAT-180", null, production, null, null, "PRODUCTION", "WO-18");

            BaseBatch batch = batchService.find(MATERIAL, "BM-MAT-180");
            assertEquals(180, batch.getShelfLifeDays());
            assertEquals(LocalDate.of(2026, 11, 28), batch.getExpiryDate());
        } finally {
            material.setShelfLifeDays(null);
            materialMapper.updateById(material);
        }
    }

    @Test
    @DisplayName("物料不维护保质期：只给生产日期不推算失效日期，批次仍不受效期拦截")
    void ensureBatchWithoutMaterialShelfLifeLeavesExpiryEmpty() {
        batchService.ensureBatch(MATERIAL, "BM-NO-SHELF", null, LocalDate.of(2026, 6, 1), null, null,
                "PRODUCTION", "WO-19");

        BaseBatch batch = batchService.find(MATERIAL, "BM-NO-SHELF");
        assertNull(batch.getExpiryDate());
        assertNull(batch.getShelfLifeDays());
    }

    @Test
    @DisplayName("调用方显式给失效日期：优先于物料保质期推算（供方给的有效期更准）")
    void explicitExpiryWinsOverMaterialShelfLife() {
        BaseMaterial material = materialMapper.selectById(MATERIAL);
        material.setShelfLifeDays(180);
        materialMapper.updateById(material);
        try {
            batchService.ensureBatch(MATERIAL, "BM-EXPLICIT", null, LocalDate.of(2026, 1, 1),
                    LocalDate.of(2027, 3, 31), null, "PURCHASE", "RK-1");

            BaseBatch batch = batchService.find(MATERIAL, "BM-EXPLICIT");
            assertEquals(LocalDate.of(2027, 3, 31), batch.getExpiryDate());
        } finally {
            material.setShelfLifeDays(null);
            materialMapper.updateById(material);
        }
    }

    // ------------------------------------------------------------ 出库守卫

    @Test
    @DisplayName("已过期批次指定出库：拒绝并点名失效日期，库存分文不动")
    void expiredBatchRejectedOnExplicitIssue() {
        inbound(B_EXPIRED, "10", "5", LocalDate.now().minusDays(200), LocalDate.now().minusDays(1));

        BusinessException ex = assertThrows(BusinessException.class, () ->
                inventoryService.issue(MATERIAL, WAREHOUSE, B_EXPIRED, new BigDecimal("2"),
                        "MES_OUT", "BM", 1L, "BM-EXPIRED"));
        assertEquals(10001, ex.getCode());
        assertTrue(ex.getMessage().contains(LocalDate.now().minusDays(1).toString()), "报错要点名失效日期：" + ex.getMessage());
        assertEquals(0, new BigDecimal("10").compareTo(
                inventoryService.getStock(MATERIAL, WAREHOUSE, B_EXPIRED).getQuantity()));
    }

    @Test
    @DisplayName("冻结批次指定出库：拒绝，解冻后放行")
    void frozenBatchRejectedUntilUnfrozen() {
        inbound(B_FROZEN, "10", "5", null, LocalDate.now().plusDays(100));
        BaseBatch batch = batchService.find(MATERIAL, B_FROZEN);
        batchService.changeStatus(batch.getId(), "FROZEN");

        BusinessException ex = assertThrows(BusinessException.class, () ->
                inventoryService.issue(MATERIAL, WAREHOUSE, B_FROZEN, new BigDecimal("2"),
                        "MES_OUT", "BM", 2L, "BM-FROZEN"));
        assertEquals(10001, ex.getCode());
        assertTrue(ex.getMessage().contains("冻结"), ex.getMessage());

        batchService.changeStatus(batch.getId(), "ACTIVE");
        IssueResult ok = inventoryService.issue(MATERIAL, WAREHOUSE, B_FROZEN, new BigDecimal("2"),
                "MES_OUT", "BM", 3L, "BM-UNFROZEN");
        assertEquals(B_FROZEN, ok.batchNos(), "解冻后应放行并指定该批");
    }

    @Test
    @DisplayName("未指定批次时不因批次过期而拒绝：只有过期批次有货也能出（报的是数量，不是效期）")
    void autoAllocationStillToleratesExpiredBatch() {
        inbound(B_EXPIRED, "10", "5", LocalDate.now().minusDays(200), LocalDate.now().minusDays(1));

        IssueResult result = inventoryService.issue(MATERIAL, WAREHOUSE, null, new BigDecimal("4"),
                "MES_OUT", "BM", 4L, "BM-AUTO-EXPIRED");
        assertEquals(B_EXPIRED, result.batchNos());
    }

    // ------------------------------------------------------------ 分配顺序

    @Test
    @DisplayName("FEFO：先到期先出，与建账先后无关")
    void fefoPicksEarliestExpiry() {
        // 先建账的是「晚到期」批，FIFO 会先扣它；FEFO 必须扣早到期的
        inbound(B_LATE, "10", "7", null, LocalDate.now().plusDays(400));
        inbound(B_EARLY, "10", "5", null, LocalDate.now().plusDays(100));

        IssueResult result = inventoryService.issue(MATERIAL, WAREHOUSE, null, new BigDecimal("3"),
                "MES_OUT", "BM", 5L, "BM-FEFO", InventoryService.STRATEGY_FEFO);
        assertEquals(B_EARLY, result.batchNos());
        assertEquals(0, new BigDecimal("10").compareTo(
                inventoryService.getStock(MATERIAL, WAREHOUSE, B_LATE).getQuantity()), "晚到期批不能被 FEFO 选中");
    }

    @Test
    @DisplayName("FIFO（默认策略）不受效期影响：仍按建账顺序，默认优先")
    void fifoIgnoresExpiryOrder() {
        inbound(B_LATE, "10", "7", null, LocalDate.now().plusDays(400));
        inbound(B_EARLY, "10", "5", null, LocalDate.now().plusDays(100));

        IssueResult result = inventoryService.issue(MATERIAL, WAREHOUSE, null, new BigDecimal("3"),
                "MES_OUT", "BM", 6L, "BM-FIFO");
        assertEquals(B_LATE, result.batchNos());
    }

    @Test
    @DisplayName("FEFO：无失效日期的批次排最后，不占用先出位置")
    void fefoPutsNoExpiryLast() {
        inbound("BM-NOEXP", "10", "6", null, null);
        inbound(B_EARLY, "10", "5", null, LocalDate.now().plusDays(100));

        IssueResult result = inventoryService.issue(MATERIAL, WAREHOUSE, null, new BigDecimal("2"),
                "MES_OUT", "BM", 7L, "BM-FEFO-NULL", InventoryService.STRATEGY_FEFO);
        assertEquals(B_EARLY, result.batchNos());
    }

    @Test
    @DisplayName("FEFO 不主动挑过期批次：有过期批与效期正常批时，先出效期正常的")
    void fefoNeverPrefersExpiredBatch() {
        // 过期批建账更早、失效日期也更早，若不垫底，FEFO 的日期升序会把它排在最前
        inbound(B_EXPIRED, "10", "5", LocalDate.now().minusDays(300), LocalDate.now().minusDays(1));
        inbound(B_EARLY, "10", "6", null, LocalDate.now().plusDays(100));

        IssueResult result = inventoryService.issue(MATERIAL, WAREHOUSE, null, new BigDecimal("3"),
                "MES_OUT", "BM", 9L, "BM-FEFO-NOEXPIRED", InventoryService.STRATEGY_FEFO);
        assertEquals(B_EARLY, result.batchNos(), "过期批次必须垫底，不能被策略主动挑出发料");
        assertEquals(0, new BigDecimal("10").compareTo(
                inventoryService.getStock(MATERIAL, WAREHOUSE, B_EXPIRED).getQuantity()));
    }

    @Test
    @DisplayName("FIFO 同样不主动挑过期批次：默认策略也把过期批排在最后")
    void fifoAlsoDeprioritizesExpiredBatch() {
        inbound(B_EXPIRED, "10", "5", null, LocalDate.now().minusDays(1));
        inbound(B_LATE, "10", "7", null, LocalDate.now().plusDays(400));

        IssueResult result = inventoryService.issue(MATERIAL, WAREHOUSE, null, new BigDecimal("2"),
                "MES_OUT", "BM", 10L, "BM-FIFO-NOEXPIRED");
        assertEquals(B_LATE, result.batchNos());
    }

    // ------------------------------------------------------------ 追溯与筛选

    @Test
    @DisplayName("追溯：入库来源与出库去向都按流水给出单号与数量")
    void traceListsInboundAndOutbound() {
        inbound(B_EARLY, "10", "5", LocalDate.now().minusDays(5), LocalDate.now().plusDays(200));
        inbound(B_EARLY, "6", "5", null, null); // 同日第二批入库：只补空缺，不影响数量
        inventoryService.issue(MATERIAL, WAREHOUSE, B_EARLY, new BigDecimal("4"),
                "MES_OUT", "MES_ISSUE", 8L, "WO-TRACE-1");

        BatchTraceView trace = batchQueryService.trace(batchService.find(MATERIAL, B_EARLY).getId());
        assertEquals(2, trace.getInbound().size());
        assertEquals(1, trace.getOutbound().size());
        assertEquals(0, new BigDecimal("16").compareTo(trace.getInbound().get(0).getAbsQty()
                .add(trace.getInbound().get(1).getAbsQty())));
        assertEquals("WO-TRACE-1", trace.getOutbound().get(0).getBizNo(), "出库行要能反查到 MES 领料");
        assertEquals("MES_ISSUE", trace.getOutbound().get(0).getBizType());
        assertEquals(0, new BigDecimal("12").compareTo(trace.getBalanceQty()), "结存 = 入库 - 出库");
    }

    @Test
    @DisplayName("临期筛选：NEAR_EXPIRY 只回 30 天内到期的档案，EXPIRED 只回已过期的")
    void pageFiltersByExpiryStatus() {
        inbound(B_EARLY, "1", "5", null, LocalDate.now().plusDays(10));   // 临期
        inbound(B_LATE, "1", "5", null, LocalDate.now().plusDays(400));   // 正常
        inbound(B_EXPIRED, "1", "5", null, LocalDate.now().minusDays(3)); // 过期

        List<String> near = batchQueryService.page(1, 20, null, MATERIAL, "NEAR_EXPIRY", null)
                .getRecords().stream().map(BatchView::getBatchNo).toList();
        assertEquals(List.of(B_EARLY), near);
        assertTrue(batchQueryService.page(1, 20, null, MATERIAL, "NEAR_EXPIRY", null)
                .getRecords().get(0).getNearExpiry());

        List<String> expired = batchQueryService.page(1, 20, null, MATERIAL, "EXPIRED", null)
                .getRecords().stream().map(BatchView::getBatchNo).toList();
        assertEquals(List.of(B_EXPIRED), expired);
        BatchView expiredView = batchQueryService.page(1, 20, null, MATERIAL, "EXPIRED", null).getRecords().get(0);
        assertEquals("EXPIRED", expiredView.getStatus(), "过期由失效日期实时计算，不需要定时任务改状态");
        assertTrue(expiredView.getRemainingDays() < 0);

        List<String> normal = batchQueryService.page(1, 20, null, MATERIAL, "NORMAL", null)
                .getRecords().stream().map(BatchView::getBatchNo).toList();
        assertEquals(List.of(B_LATE), normal);
        BatchView normalView = batchQueryService.page(1, 20, null, MATERIAL, "NORMAL", null).getRecords().get(0);
        assertFalse(normalView.getNearExpiry());
        assertEquals(0, new BigDecimal("1").compareTo(normalView.getQty()), "列表要带跨仓结存");
    }

    // ------------------------------------------------------------ 辅助

    private void inbound(String batch, String qty, String price, LocalDate production, LocalDate expiry) {
        inventoryService.increase(MATERIAL, WAREHOUSE,
                new BatchInfo(batch, null, production, expiry, null),
                new BigDecimal(qty), new BigDecimal(price), "PUR_IN", "BM", 1L, "BM-IN-" + batch);
    }

    /** 造一张已审核采购订单 + 草稿入库单（明细带批次属性） */
    private PurchaseReceive newReceive(String qty, String batch, String supplierBatch,
                                       LocalDate production, LocalDate expiry) {
        PurchaseOrderRequest orderReq = new PurchaseOrderRequest();
        orderReq.setSupplierId(SUPPLIER);
        orderReq.setOrderDate(LocalDate.now());
        PurchaseOrderRequest.Item orderItem = new PurchaseOrderRequest.Item();
        orderItem.setMaterialId(MATERIAL);
        orderItem.setQuantity(new BigDecimal(qty));
        orderItem.setPrice(new BigDecimal("5"));
        orderReq.setItems(List.of(orderItem));
        PurchaseOrder order = orderService.create(orderReq);
        orderService.submit(order.getId());
        orderService.approve(order.getId());

        PurchaseOrderItem poItem = orderItemMapper.selectList(
                        new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<PurchaseOrderItem>()
                                .eq(PurchaseOrderItem::getOrderId, order.getId()))
                .get(0);
        ReceiveRequest req = new ReceiveRequest();
        req.setOrderId(order.getId());
        req.setWarehouseId(WAREHOUSE);
        req.setReceiveDate(LocalDate.now());
        ReceiveRequest.Item item = new ReceiveRequest.Item();
        item.setOrderItemId(poItem.getId());
        item.setQuantity(new BigDecimal(qty));
        item.setBatchNo(batch);
        item.setSupplierBatchNo(supplierBatch);
        item.setProductionDate(production);
        item.setExpiryDate(expiry);
        req.setItems(List.of(item));
        return receiveService.create(req);
    }

    private void seedBaseData() {
        if (materialMapper.selectById(MATERIAL) == null) {
            BaseMaterial material = new BaseMaterial();
            material.setId(MATERIAL);
            material.setCode("BM-MAT");
            material.setName("批次档案测试物料");
            material.setUnit("PCS");
            material.setStatus("ENABLED");
            material.setDeleted(false);
            materialMapper.insert(material);
        }
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse warehouse = new BaseWarehouse();
            warehouse.setId(WAREHOUSE);
            warehouse.setCode("BM-WH");
            warehouse.setName("批次档案测试仓");
            warehouse.setStatus("ENABLED");
            warehouse.setDeleted(false);
            warehouseMapper.insert(warehouse);
        }
        if (supplierMapper.selectById(SUPPLIER) == null) {
            BaseSupplier supplier = new BaseSupplier();
            supplier.setId(SUPPLIER);
            supplier.setCode("BM-SUP");
            supplier.setName("批次档案测试供应商");
            supplier.setStatus("ENABLED");
            supplier.setDeleted(false);
            supplierMapper.insert(supplier);
        }
    }
}
