package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.dto.QualityTag;
import com.yichen.inventory.dto.StatusTransferRequest;
import com.yichen.inventory.entity.InvStatusTransfer;
import com.yichen.inventory.entity.InvStock;
import com.yichen.inventory.entity.InvTransaction;
import com.yichen.inventory.service.InvStatusTransferService;
import com.yichen.inventory.service.InventoryService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 库存状态维度（M14）：非限制 / 质检 / 冻结。
 *
 * <p>对标 SAP MARD：不合格品进质检库存、不可用；可用量只算非限制；
 * 状态之间靠转移单搬数量，成本单价不变。
 */
class StockStatusTest extends PostgresIntegrationTest {

    private static final Long MATERIAL = 880501L;
    private static final Long MATERIAL2 = 880502L;
    private static final Long WAREHOUSE = 880503L;

    @Autowired private InventoryService inventoryService;
    @Autowired private InvStatusTransferService statusTransferService;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        for (Long materialId : List.of(MATERIAL, MATERIAL2)) {
            jdbc.update("DELETE FROM inv_transaction WHERE material_id = ?", materialId);
            jdbc.update("DELETE FROM inv_stock WHERE material_id = ?", materialId);
            jdbc.update("DELETE FROM inv_stock_daily WHERE material_id = ?", materialId);
        }
        jdbc.update("DELETE FROM inv_status_transfer_item");
        jdbc.update("DELETE FROM inv_status_transfer");
        material(MATERIAL, "STAT-001");
        material(MATERIAL2, "STAT-002");
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse warehouse = new BaseWarehouse();
            warehouse.setId(WAREHOUSE);
            warehouse.setCode("STAT-WH");
            warehouse.setName("状态测试仓");
            warehouse.setStatus("ENABLED");
            warehouse.setDeleted(false);
            warehouseMapper.insert(warehouse);
        }
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("不合格品入库：进质检库存，不增加可用量，流水标记 QC 并保留质量结论")
    void unqualifiedGoesToQcStock() {
        inventoryService.increase(MATERIAL, WAREHOUSE, new BigDecimal("6"), new BigDecimal("8"),
                "FIN_IN", "MES_WO", 1L, "WO-STAT-1",
                new QualityTag("UNQUALIFIED", "QI202612170001"));

        InvStock stock = inventoryService.getStock(MATERIAL, WAREHOUSE);
        assertEquals(0, BigDecimal.ZERO.compareTo(stock.getQuantity()), "不合格品不能进可用库存");
        assertEquals(0, new BigDecimal("6").compareTo(stock.getQcQty()), "6 件应落质检库存");
        assertEquals(0, new BigDecimal("8").compareTo(stock.getCostPrice()), "质检库存同样计价");

        InvTransaction tx = lastTransaction();
        assertEquals("QC", tx.getStockStatus());
        assertEquals("UNQUALIFIED", tx.getQualityStatus());
        assertEquals("QI202612170001", tx.getInspectionNo());
        assertEquals(0, new BigDecimal("6").compareTo(tx.getBalanceQty()), "流水余额记该状态变动后的数量");
    }

    @Test
    @DisplayName("合格与不合格混合入库：三状态共用一份移动加权成本")
    void mixedInboundSharesOneCost() {
        inventoryService.increase(MATERIAL, WAREHOUSE, new BigDecimal("10"), new BigDecimal("10"),
                "PUR_IN", "PURCHASE_RECEIVE", 1L, "RCV-STAT-1");
        inventoryService.increase(MATERIAL, WAREHOUSE, new BigDecimal("10"), new BigDecimal("20"),
                "FIN_IN", "MES_WO", 2L, "WO-STAT-2",
                new QualityTag("UNQUALIFIED", "QI202612170002"));

        InvStock stock = inventoryService.getStock(MATERIAL, WAREHOUSE);
        assertEquals(0, new BigDecimal("10").compareTo(stock.getQuantity()));
        assertEquals(0, new BigDecimal("10").compareTo(stock.getQcQty()));
        // (10*10 + 10*20) / 20 = 15，质检库存没有被排除在成本之外
        assertEquals(0, new BigDecimal("15").compareTo(stock.getCostPrice()));
    }

    @Test
    @DisplayName("出库只从非限制扣：质检库存不可用，报错要说清库存去哪了")
    void outboundCannotUseQcStock() {
        inventoryService.increase(MATERIAL, WAREHOUSE, new BigDecimal("3"), new BigDecimal("5"),
                "PUR_IN", "PURCHASE_RECEIVE", 1L, "RCV-STAT-3");
        inventoryService.increase(MATERIAL, WAREHOUSE, new BigDecimal("7"), new BigDecimal("5"),
                "FIN_IN", "MES_WO", 2L, "WO-STAT-3",
                new QualityTag("UNQUALIFIED", "QI202612170003"));

        BusinessException e = assertThrows(BusinessException.class,
                () -> inventoryService.decrease(MATERIAL, WAREHOUSE, new BigDecimal("5"),
                        "SAL_OUT", "SALES_DELIVERY", 3L, "DEL-STAT-1"));
        assertEquals(30001, e.getCode());
        assertTrue(e.getMessage().contains("另有质检库存 7"), "报错要提示被隔离的库存，实际：" + e.getMessage());

        // 可用量内的出库照常
        inventoryService.decrease(MATERIAL, WAREHOUSE, new BigDecimal("3"),
                "SAL_OUT", "SALES_DELIVERY", 3L, "DEL-STAT-2");
        InvStock stock = inventoryService.getStock(MATERIAL, WAREHOUSE);
        assertEquals(0, BigDecimal.ZERO.compareTo(stock.getQuantity()));
        assertEquals(0, new BigDecimal("7").compareTo(stock.getQcQty()), "出库不能动质检库存");
    }

    @Test
    @DisplayName("状态转移：质检转非限制审核后两边数量对调、写两条镜像流水，成本不变")
    void transferQcToUnrestricted() {
        inventoryService.increase(MATERIAL, WAREHOUSE, new BigDecimal("8"), new BigDecimal("6"),
                "FIN_IN", "MES_WO", 1L, "WO-STAT-4",
                new QualityTag("UNQUALIFIED", "QI202612170004"));

        StatusTransferRequest req = new StatusTransferRequest();
        req.setFromStatus(InventoryService.STATUS_QC);
        req.setToStatus(InventoryService.STATUS_UNRESTRICTED);
        StatusTransferRequest.Item item = new StatusTransferRequest.Item();
        item.setMaterialId(MATERIAL);
        item.setWarehouseId(WAREHOUSE);
        item.setQuantity(new BigDecimal("8"));
        req.setItems(List.of(item));

        InvStatusTransfer transfer = statusTransferService.create(req);
        assertEquals("DRAFT", transfer.getStatus());
        assertTrue(transfer.getDocNo().startsWith("ST"), "单号应以 ST 开头，实际：" + transfer.getDocNo());

        statusTransferService.approve(transfer.getId());

        InvStock stock = inventoryService.getStock(MATERIAL, WAREHOUSE);
        assertEquals(0, new BigDecimal("8").compareTo(stock.getQuantity()), "审核后 8 件变成可用");
        assertEquals(0, BigDecimal.ZERO.compareTo(stock.getQcQty()));
        assertEquals(0, new BigDecimal("6").compareTo(stock.getCostPrice()), "转移不改成本单价");

        Integer mirror = jdbc.queryForObject(
                "SELECT COUNT(*) FROM inv_transaction WHERE biz_type = 'STATUS_TRANSFER' AND biz_id = ?",
                Integer.class, transfer.getId());
        assertEquals(2, mirror, "一次转移写两条镜像流水（源状态出、目标状态入）");
        Integer approved = jdbc.queryForObject(
                "SELECT COUNT(*) FROM inv_status_transfer WHERE id = ? AND status = 'APPROVED'",
                Integer.class, transfer.getId());
        assertEquals(1, approved);
    }

    @Test
    @DisplayName("方向与数量守卫：同状态拒绝、超量拒绝、两张草稿抢同一批质检库存时后审的整单回滚")
    void directionAndConcurrencyGuards() {
        // 同状态方向
        StatusTransferRequest same = request(InventoryService.STATUS_QC, InventoryService.STATUS_QC, "1");
        BusinessException sameErr = assertThrows(BusinessException.class,
                () -> statusTransferService.create(same));
        assertEquals(30002, sameErr.getCode());

        // 超量：只有 5 件质检库存，要转 6
        inventoryService.increase(MATERIAL, WAREHOUSE, new BigDecimal("5"), new BigDecimal("4"),
                "FIN_IN", "MES_WO", 1L, "WO-STAT-5",
                new QualityTag("UNQUALIFIED", "QI202612170005"));
        BusinessException over = assertThrows(BusinessException.class,
                () -> statusTransferService.create(
                        request(InventoryService.STATUS_QC, InventoryService.STATUS_UNRESTRICTED, "6")));
        assertEquals(30001, over.getCode());

        // 并发：两张各 4 的草稿都创建成功（创建时都是软校验），先审先得，后审的必须失败
        InvStatusTransfer first = statusTransferService.create(
                request(InventoryService.STATUS_QC, InventoryService.STATUS_UNRESTRICTED, "4"));
        InvStatusTransfer second = statusTransferService.create(
                request(InventoryService.STATUS_QC, InventoryService.STATUS_UNRESTRICTED, "4"));

        statusTransferService.approve(first.getId());
        BusinessException secondErr = assertThrows(BusinessException.class,
                () -> statusTransferService.approve(second.getId()));
        assertEquals(30001, secondErr.getCode(), "第二张单的质检库存已被第一张用掉");

        InvStock stock = inventoryService.getStock(MATERIAL, WAREHOUSE);
        assertEquals(0, new BigDecimal("4").compareTo(stock.getQuantity()), "只有第一张单生效");
        assertEquals(0, new BigDecimal("1").compareTo(stock.getQcQty()), "质检库存剩 1");
        String secondStatus = jdbc.queryForObject(
                "SELECT status FROM inv_status_transfer WHERE id = ?", String.class, second.getId());
        assertEquals("DRAFT", secondStatus, "失败的单不能变成 APPROVED");
    }

    // ---------------------------------------------------------------- 辅助

    private StatusTransferRequest request(String from, String to, String qty) {
        StatusTransferRequest req = new StatusTransferRequest();
        req.setFromStatus(from);
        req.setToStatus(to);
        StatusTransferRequest.Item item = new StatusTransferRequest.Item();
        item.setMaterialId(MATERIAL);
        item.setWarehouseId(WAREHOUSE);
        item.setQuantity(new BigDecimal(qty));
        req.setItems(List.of(item));
        return req;
    }

    private InvTransaction lastTransaction() {
        return jdbc.queryForObject(
                "SELECT stock_status, quality_status, inspection_no, balance_qty FROM inv_transaction "
                        + "WHERE material_id = ? ORDER BY id DESC LIMIT 1",
                (rs, i) -> {
                    InvTransaction tx = new InvTransaction();
                    tx.setStockStatus(rs.getString("stock_status"));
                    tx.setQualityStatus(rs.getString("quality_status"));
                    tx.setInspectionNo(rs.getString("inspection_no"));
                    tx.setBalanceQty(rs.getBigDecimal("balance_qty"));
                    return tx;
                }, MATERIAL);
    }

    private void material(Long id, String code) {
        if (materialMapper.selectById(id) != null) {
            return;
        }
        BaseMaterial material = new BaseMaterial();
        material.setId(id);
        material.setCode(code);
        material.setName("库存状态测试物料" + code);
        material.setUnit("PCS");
        material.setStatus("ENABLED");
        material.setDeleted(false);
        materialMapper.insert(material);
    }
}
