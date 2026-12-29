package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.service.InventoryService;
import com.yichen.openapi.dto.SubcontractIssueWriteRequest;
import com.yichen.openapi.dto.SubcontractIssueWriteResponse;
import com.yichen.openapi.dto.SubcontractStatusView;
import com.yichen.openapi.dto.SubcontractWriteRequest;
import com.yichen.openapi.dto.SubcontractWriteResponse;
import com.yichen.openapi.service.OpenApiSubcontractService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M119 委外发料：开放平台按工序归集组件发料。
 *
 * <p>核心锁点：发料<b>只</b>产生 {@code SUBCON_OUT}（不许再叠一条 {@code MES_OUT}）——
 * 两条路都走会让 ERP 双扣库存、双记 1405（见 docs/subcontract-issue-design.md D4）。</p>
 */
class OpenApiSubcontractIssueTest extends PostgresIntegrationTest {

    private static final Long FINISHED = 883201L;
    private static final Long COMPONENT = 883202L;
    private static final Long SUPPLIER = 883203L;
    private static final Long WAREHOUSE = 883204L;
    private static final String APP_KEY = "ak_subcontract_issue_test";
    private static final LocalDate DATE = LocalDate.of(2099, 4, 1);

    @Autowired private OpenApiSubcontractService service;
    @Autowired private InventoryService inventoryService;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseSupplierMapper supplierMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("DELETE FROM pur_subcontract_issue_item WHERE issue_id IN (SELECT i.id FROM pur_subcontract_issue i "
                + "WHERE i.subcontract_id IN (SELECT id FROM pur_subcontract WHERE supplier_id = ?))", SUPPLIER);
        jdbc.update("DELETE FROM pur_subcontract_issue WHERE subcontract_id IN "
                + "(SELECT id FROM pur_subcontract WHERE supplier_id = ?)", SUPPLIER);
        jdbc.update("DELETE FROM pur_subcontract_component WHERE subcontract_id IN "
                + "(SELECT id FROM pur_subcontract WHERE supplier_id = ?)", SUPPLIER);
        jdbc.update("DELETE FROM pur_subcontract_item WHERE subcontract_id IN "
                + "(SELECT id FROM pur_subcontract WHERE supplier_id = ?)", SUPPLIER);
        jdbc.update("DELETE FROM pur_subcontract WHERE supplier_id = ?", SUPPLIER);
        jdbc.update("DELETE FROM sys_open_idempotency WHERE app_key = ?", APP_KEY);

        material(FINISHED, "SC-ISS-FG", "委外发料成品");
        material(COMPONENT, "SC-ISS-CP", "委外发料组件");
        if (supplierMapper.selectById(SUPPLIER) == null) {
            BaseSupplier supplier = new BaseSupplier();
            supplier.setId(SUPPLIER);
            supplier.setCode("SC-ISS-SUP");
            supplier.setName("委外发料供应商");
            supplier.setStatus("ENABLED");
            supplier.setDeleted(false);
            supplierMapper.insert(supplier);
        }
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse wh = new BaseWarehouse();
            wh.setId(WAREHOUSE);
            wh.setCode("SC-ISS-WH");
            wh.setName("委外发料仓");
            wh.setStatus("ENABLED");
            wh.setDeleted(false);
            warehouseMapper.insert(wh);
        }
        // 组件库存 100 @ 10.00（走真实入库，出库成本才真实）
        if (stockQty(COMPONENT).signum() == 0) {
            inventoryService.increase(COMPONENT, WAREHOUSE, (String) null, new BigDecimal("100"), new BigDecimal("10"),
                    "OTHER_IN", "SEED", 883200L, "SEED-M119");
        }
    }

    // ------------------------------------------------------------------ 发料

    @Test
    @DisplayName("发料成功：SUBCON_OUT 一条、SCL 单号、组件已发量 + 待发量、成本按出库实际")
    void issuePostsSubcontractOut() {
        SubcontractWriteResponse created = service.write(APP_KEY, orderRequest("SC-ISS-1", "10", "idem-1"), "hash-1");
        BigDecimal stockBefore = stockQty(COMPONENT);

        SubcontractIssueWriteResponse res = service.issue(APP_KEY, created.getBizNo(),
                issueRequest("issue-1", new BigDecimal("4")), "ihash-1");

        assertEquals(created.getBizNo(), res.getBizNo());
        assertTrue(res.getIssueNo().startsWith("SCL"), "发料单号前缀应是 SCL：" + res.getIssueNo());
        assertEquals(latestIssueNo(created.getBizNo()), res.getIssueNo(),
                "回执单号必须是本次新建的那张（issues 列表倒序，取末条会拿到最旧的一张）");
        assertEquals(1, res.getPostedLines());
        assertEquals(0, new BigDecimal("40").compareTo(res.getTotalCostAmount()), "4 × 10 = 40");
        assertFalse(res.isIdempotent());

        assertEquals(1, count("SELECT COUNT(*) FROM inv_transaction WHERE material_id = ? AND trans_type = 'SUBCON_OUT'",
                COMPONENT), "只写一条 SUBCON_OUT");
        assertEquals(0, count("SELECT COUNT(*) FROM inv_transaction WHERE material_id = ? AND trans_type = 'MES_OUT'",
                COMPONENT), "委外发料不许再写 MES_OUT（会双扣库存）");
        assertEquals(0, stockBefore.subtract(new BigDecimal("4")).compareTo(stockQty(COMPONENT)), "库存 100 − 4");

        SubcontractStatusView after = service.status(List.of("SC-ISS-1")).get(0);
        SubcontractStatusView.Component comp = after.getItems().get(0).getComponents().get(0);
        assertEquals(0, new BigDecimal("4").compareTo(comp.getIssuedQty()));
        assertEquals(0, new BigDecimal("56").compareTo(comp.getPendingQty()), "60 − 4");
        assertEquals(0, new BigDecimal("56").compareTo(res.getComponentPending().get(0).getPendingQty()),
                "回体待发量与查询一致");
    }

    @Test
    @DisplayName("连发两次：第二次回执返回自己的单号，不是上一次那张")
    void secondIssueReportsItsOwnDocNo() {
        SubcontractWriteResponse created = service.write(APP_KEY, orderRequest("SC-ISS-1B", "10", "idem-1b"), "hash-1b");

        SubcontractIssueWriteResponse first = service.issue(APP_KEY, created.getBizNo(),
                issueRequest("issue-1b-a", new BigDecimal("4")), "ihash-1b-a");
        SubcontractIssueWriteResponse second = service.issue(APP_KEY, created.getBizNo(),
                issueRequest("issue-1b-b", new BigDecimal("3")), "ihash-1b-b");

        assertNotEquals(first.getIssueNo(), second.getIssueNo(), "两张发料单不能报同一个单号");
        assertEquals(latestIssueNo(created.getBizNo()), second.getIssueNo(),
                "第二次回执必须是库内最新的那张发料单");
    }

    @Test
    @DisplayName("超发：10001 超出待发量，库存与发料单都不动")
    void overIssueRejected() {
        SubcontractWriteResponse created = service.write(APP_KEY, orderRequest("SC-ISS-2", "10", "idem-2"), "hash-2");
        BigDecimal stockBefore = stockQty(COMPONENT);

        BusinessException e = assertThrows(BusinessException.class, () -> service.issue(APP_KEY, created.getBizNo(),
                issueRequest("issue-2", new BigDecimal("61")), "ihash-2"));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertEquals(0, stockBefore.compareTo(stockQty(COMPONENT)), "超发不许扣库存");
        assertEquals(0, count("SELECT COUNT(*) FROM pur_subcontract_issue WHERE subcontract_id IN "
                + "(SELECT id FROM pur_subcontract WHERE supplier_id = ?)", SUPPLIER), "不留发料单");
    }

    @Test
    @DisplayName("同幂等键重放：idempotent=true，SUBCON_OUT 仍只有一条")
    void sameIssueIdemKeyReplays() {
        SubcontractWriteResponse created = service.write(APP_KEY, orderRequest("SC-ISS-3", "10", "idem-3"), "hash-3");
        SubcontractIssueWriteResponse first = service.issue(APP_KEY, created.getBizNo(),
                issueRequest("issue-3", new BigDecimal("4")), "ihash-3");
        SubcontractIssueWriteResponse again = service.issue(APP_KEY, created.getBizNo(),
                issueRequest("issue-3", new BigDecimal("4")), "ihash-3");

        assertTrue(again.isIdempotent());
        assertEquals(first.getIssueNo(), again.getIssueNo());
        assertEquals(1, count("SELECT COUNT(*) FROM inv_transaction WHERE material_id = ? AND trans_type = 'SUBCON_OUT'",
                COMPONENT));
    }

    @Test
    @DisplayName("同幂等键不同数量：40001，不静默多发")
    void sameIssueIdemKeyDifferentBodyConflicts() {
        SubcontractWriteResponse created = service.write(APP_KEY, orderRequest("SC-ISS-4", "10", "idem-4"), "hash-4");
        service.issue(APP_KEY, created.getBizNo(), issueRequest("issue-4", new BigDecimal("4")), "ihash-4a");

        BusinessException e = assertThrows(BusinessException.class, () -> service.issue(APP_KEY, created.getBizNo(),
                issueRequest("issue-4", new BigDecimal("5")), "ihash-4b"));
        assertEquals(ErrorCode.IDEMPOTENCY_CONFLICT.getCode(), e.getCode());
        assertEquals(1, count("SELECT COUNT(*) FROM inv_transaction WHERE material_id = ? AND trans_type = 'SUBCON_OUT'",
                COMPONENT));
    }

    @Test
    @DisplayName("无组件委外单发料：10001 提示没有组件行")
    void orderWithoutComponentRejected() {
        SubcontractWriteRequest req = orderRequest("SC-ISS-5", "10", "idem-5");
        req.getItems().get(0).setComponents(new ArrayList<>());
        SubcontractWriteResponse created = service.write(APP_KEY, req, "hash-5");

        BusinessException e = assertThrows(BusinessException.class, () -> service.issue(APP_KEY, created.getBizNo(),
                issueRequest("issue-5", BigDecimal.ONE), "ihash-5"));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("没有物料"), e.getMessage());
    }

    @Test
    @DisplayName("委外单不存在：404 语义")
    void orderMissingRejected() {
        BusinessException e = assertThrows(BusinessException.class, () -> service.issue(APP_KEY, "SC-NOT-EXIST",
                issueRequest("issue-6", BigDecimal.ONE), "ihash-6"));
        assertEquals(ErrorCode.NOT_FOUND.getCode(), e.getCode());
    }

    @Test
    @DisplayName("未审核（SUBMITTED）发料被拒：30002")
    void issueRequiresApproved() {
        SubcontractWriteResponse created = service.write(APP_KEY, orderRequest("SC-ISS-7", "10", "idem-7"), "hash-7");
        jdbc.update("UPDATE pur_subcontract SET status = 'SUBMITTED' WHERE doc_no = ?", created.getBizNo());

        BusinessException e = assertThrows(BusinessException.class, () -> service.issue(APP_KEY, created.getBizNo(),
                issueRequest("issue-7", BigDecimal.ONE), "ihash-7"));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e.getCode());
    }

    @Test
    @DisplayName("同一成品行下不许重复组件物料——ERP 建单就拒，所以发料侧「多行命中要 lineNo」是防御分支")
    void duplicatedComponentRejectedAtCreate() {
        SubcontractWriteRequest req = orderRequest("SC-ISS-8", "10", "idem-8");
        req.getItems().get(0).getComponents().add(component(COMPONENT, "1"));

        BusinessException e = assertThrows(BusinessException.class, () -> service.write(APP_KEY, req, "hash-8"));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("不能重复"), e.getMessage());
        assertEquals(0, count("SELECT COUNT(*) FROM pur_subcontract WHERE supplier_id = ?", SUPPLIER), "不留委外单");
    }

    @Test
    @DisplayName("发料数量 ≤ 0 / 缺物料：10001")
    void issueLineGuards() {
        SubcontractWriteResponse created = service.write(APP_KEY, orderRequest("SC-ISS-9", "10", "idem-9"), "hash-9");

        SubcontractIssueWriteRequest zero = issueRequest("issue-9a", BigDecimal.ZERO);
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), assertThrows(BusinessException.class,
                () -> service.issue(APP_KEY, created.getBizNo(), zero, "ihash-9a")).getCode());

        SubcontractIssueWriteRequest noMaterial = issueRequest("issue-9b", BigDecimal.ONE);
        noMaterial.getLines().get(0).setMaterialId(null);
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), assertThrows(BusinessException.class,
                () -> service.issue(APP_KEY, created.getBizNo(), noMaterial, "ihash-9b")).getCode());

        SubcontractIssueWriteRequest empty = issueRequest("issue-9c", BigDecimal.ONE);
        empty.setLines(new ArrayList<>());
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), assertThrows(BusinessException.class,
                () -> service.issue(APP_KEY, created.getBizNo(), empty, "ihash-9c")).getCode());
    }

    // ------------------------------------------------------------------ 夹具

    private SubcontractWriteRequest orderRequest(String externalNo, String sourceRef, String idemKey) {
        SubcontractWriteRequest req = new SubcontractWriteRequest();
        req.setIdempotencyKey(idemKey);
        req.setExternalNo(externalNo);
        req.setSourceRef(sourceRef);
        req.setSupplierId(SUPPLIER);
        req.setWarehouseId(WAREHOUSE);
        req.setSubcontractDate(DATE);
        req.setRemark("M119 委外发料 " + sourceRef);

        SubcontractWriteRequest.Item item = new SubcontractWriteRequest.Item();
        item.setMaterialId(FINISHED);
        item.setQuantity(new BigDecimal("60"));
        item.setUnitPrice(new BigDecimal("12.5"));
        item.setComponents(new ArrayList<>(List.of(component(COMPONENT, "1"))));
        req.setItems(new ArrayList<>(List.of(item)));
        return req;
    }

    private SubcontractWriteRequest.Component component(Long materialId, String qtyPerUnit) {
        SubcontractWriteRequest.Component component = new SubcontractWriteRequest.Component();
        component.setMaterialId(materialId);
        component.setQtyPerUnit(new BigDecimal(qtyPerUnit));
        return component;
    }

    private SubcontractIssueWriteRequest issueRequest(String idemKey, BigDecimal quantity) {
        SubcontractIssueWriteRequest req = new SubcontractIssueWriteRequest();
        req.setIdempotencyKey(idemKey);
        req.setIssueDate(DATE);

        SubcontractIssueWriteRequest.Line line = new SubcontractIssueWriteRequest.Line();
        line.setMaterialId(COMPONENT);
        line.setQuantity(quantity);
        req.setLines(new ArrayList<>(List.of(line)));
        return req;
    }

    private void material(Long id, String code, String name) {
        if (materialMapper.selectById(id) != null) {
            return;
        }
        BaseMaterial material = new BaseMaterial();
        material.setId(id);
        material.setCode(code);
        material.setName(name);
        material.setUnit("PCS");
        material.setPurchasePrice(new BigDecimal("10.00"));
        material.setStatus("ENABLED");
        material.setDeleted(false);
        materialMapper.insert(material);
    }

    private BigDecimal stockQty(Long materialId) {
        BigDecimal qty = jdbc.queryForObject(
                "SELECT COALESCE(SUM(quantity), 0) FROM inv_stock WHERE material_id = ? AND warehouse_id = ?",
                BigDecimal.class, materialId, WAREHOUSE);
        return qty == null ? BigDecimal.ZERO : qty;
    }

    /** 库内该委外单最新的一张发料单号（按 id 最大，不依赖视图列表顺序） */
    private String latestIssueNo(String bizNo) {
        return jdbc.queryForObject("SELECT i.doc_no FROM pur_subcontract_issue i "
                + "JOIN pur_subcontract s ON s.id = i.subcontract_id "
                + "WHERE s.doc_no = ? ORDER BY i.id DESC LIMIT 1", String.class, bizNo);
    }

    private int count(String sql, Object... args) {
        Integer count = jdbc.queryForObject(sql, Integer.class, args);
        return count == null ? 0 : count;
    }
}
