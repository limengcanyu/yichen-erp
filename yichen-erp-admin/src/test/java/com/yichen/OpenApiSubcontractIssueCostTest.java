package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.service.InventoryService;
import com.yichen.openapi.dto.SubcontractIssueWriteRequest;
import com.yichen.openapi.dto.SubcontractIssueWriteResponse;
import com.yichen.openapi.dto.SubcontractStatusView;
import com.yichen.openapi.dto.SubcontractWriteRequest;
import com.yichen.openapi.dto.SubcontractWriteResponse;
import com.yichen.openapi.service.OpenApiSubcontractService;
import com.yichen.purchase.dto.SubcontractIssueView;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M124 委外发料成本按行开放。
 *
 * <p>要锁住的事实有三条：</p>
 * <ol>
 *   <li>发料回执必须带<b>行</b>成本（M119 只回合计，MES 因此根本无法按行落账，
 *       委外发料的 {@code issued_cost_amount} 一直为 0）；</li>
 *   <li>发料单头必须落 {@code external_no}（MES 领料单号），否则历史行回填只能靠
 *       「委外单 + 物料 + 数量 + 日期」猜，同一委外单多张时必然错配；</li>
 *   <li>行顺序必须与请求顺序一致——MES 侧按下标对齐，顺序错了就是「写错行」，
 *       比不写更糟（金额挂到别的物料上）。</li>
 * </ol>
 */
class OpenApiSubcontractIssueCostTest extends PostgresIntegrationTest {

    private static final Long FINISHED = 884201L;
    private static final Long COMPONENT_A = 884202L;
    private static final Long COMPONENT_B = 884203L;
    private static final Long SUPPLIER = 884204L;
    private static final Long WAREHOUSE = 884205L;
    private static final String APP_KEY = "ak_subcontract_issue_cost_test";
    private static final LocalDate DATE = LocalDate.of(2099, 5, 1);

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

        material(FINISHED, "SC-COST-FG", "成本回执成品");
        material(COMPONENT_A, "SC-COST-CA", "成本回执组件A");
        material(COMPONENT_B, "SC-COST-CB", "成本回执组件B");
        if (supplierMapper.selectById(SUPPLIER) == null) {
            BaseSupplier supplier = new BaseSupplier();
            supplier.setId(SUPPLIER);
            supplier.setCode("SC-COST-SUP");
            supplier.setName("成本回执供应商");
            supplier.setStatus("ENABLED");
            supplier.setDeleted(false);
            supplierMapper.insert(supplier);
        }
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse wh = new BaseWarehouse();
            wh.setId(WAREHOUSE);
            wh.setCode("SC-COST-WH");
            wh.setName("成本回执仓");
            wh.setStatus("ENABLED");
            wh.setDeleted(false);
            warehouseMapper.insert(wh);
        }
        // 两个组件单价不同（10 / 25），行成本一分行就能看出有没有串行
        seedStock(COMPONENT_A, new BigDecimal("100"), new BigDecimal("10"));
        seedStock(COMPONENT_B, new BigDecimal("60"), new BigDecimal("25"));
    }

    // ------------------------------------------------------------------ 回执行成本

    @Test
    @DisplayName("N1 单行发料：回执 lines 带行成本，且与发料单行一致")
    void issueResponseCarriesLineCost() {
        SubcontractWriteResponse created = service.write(APP_KEY, orderRequest("SC-COST-1", "10", "idem-1"),
                "hash-1");

        SubcontractIssueWriteRequest req = issueRequest("issue-1", "MR-TEST-0001",
                List.of(new BigDecimal("4")));
        SubcontractIssueWriteResponse res = service.issue(APP_KEY, created.getBizNo(), req, "ihash-1");

        assertEquals(1, res.getLines().size(), "必须回行明细，否则 MES 无法按行落账");
        SubcontractIssueWriteResponse.IssueLine line = res.getLines().get(0);
        assertEquals(1, line.getLineNo());
        assertEquals(COMPONENT_A, line.getMaterialId());
        assertEquals(0, new BigDecimal("4").compareTo(line.getQuantity()));
        assertEquals(0, new BigDecimal("40").compareTo(line.getCostAmount()), "4 × 10 = 40");
        assertEquals(0, new BigDecimal("10").compareTo(line.getUnitCost()));
        assertEquals(0, new BigDecimal("40").compareTo(res.getTotalCostAmount()), "行成本之和 == 合计");
        assertEquals(0, new BigDecimal("40").compareTo(jdbc.queryForObject(
                "SELECT cost_amount FROM pur_subcontract_issue_item WHERE doc_no = ? ORDER BY line_no LIMIT 1",
                BigDecimal.class, res.getIssueNo())), "回执金额必须取自库内发料行，不重算");
    }

    @Test
    @DisplayName("N2 externalNo 落库，可按单号回查")
    void externalNoPersisted() {
        SubcontractWriteResponse created = service.write(APP_KEY, orderRequest("SC-COST-2", "10", "idem-2"),
                "hash-2");
        SubcontractIssueWriteResponse res = service.issue(APP_KEY, created.getBizNo(),
                issueRequest("issue-2", "MR-TEST-0002", List.of(new BigDecimal("3"))), "ihash-2");

        assertEquals("MR-TEST-0002", jdbc.queryForObject(
                "SELECT external_no FROM pur_subcontract_issue WHERE doc_no = ?", String.class, res.getIssueNo()));

        List<SubcontractIssueView> issues = service.issues(created.getBizNo());
        assertEquals(1, issues.size());
        assertEquals("MR-TEST-0002", issues.get(0).getExternalNo());
        assertEquals(res.getIssueNo(), issues.get(0).getDocNo());
    }

    @Test
    @DisplayName("N3 同 externalNo 二次发料：库层唯一索引拦下，只留一张单")
    void duplicateExternalNoRejected() {
        SubcontractWriteResponse created = service.write(APP_KEY, orderRequest("SC-COST-3", "10", "idem-3"),
                "hash-3");
        service.issue(APP_KEY, created.getBizNo(),
                issueRequest("issue-3a", "MR-TEST-0003", List.of(new BigDecimal("2"))), "ihash-3a");

        BigDecimal stockBefore = stockQty(COMPONENT_A);
        assertThrows(DataAccessException.class, () -> service.issue(APP_KEY, created.getBizNo(),
                issueRequest("issue-3b", "MR-TEST-0003", List.of(new BigDecimal("2"))), "ihash-3b"),
                "同一张 MES 单不许在 ERP 落两张发料单");

        assertEquals(1, count("SELECT COUNT(*) FROM pur_subcontract_issue WHERE subcontract_id IN "
                + "(SELECT id FROM pur_subcontract WHERE supplier_id = ?)", SUPPLIER));
        assertEquals(0, stockBefore.compareTo(stockQty(COMPONENT_A)), "被拦下的一次不许扣库存（事务回滚）");
    }

    @Test
    @DisplayName("N4 不传 externalNo 仍可发料（老客户端兼容），列留空")
    void missingExternalNoAllowed() {
        SubcontractWriteResponse created = service.write(APP_KEY, orderRequest("SC-COST-4", "10", "idem-4"),
                "hash-4");
        SubcontractIssueWriteResponse res = service.issue(APP_KEY, created.getBizNo(),
                issueRequest("issue-4", null, List.of(new BigDecimal("2"))), "ihash-4");

        assertNull(jdbc.queryForObject("SELECT external_no FROM pur_subcontract_issue WHERE doc_no = ?",
                String.class, res.getIssueNo()));
        assertEquals(1, res.getLines().size(), "没有 externalNo 也要回行成本");
    }

    @Test
    @DisplayName("N5 多组件多行：lines 顺序与请求顺序一致，金额各按自己物料单价")
    void multiLineOrderFollowsRequest() {
        SubcontractWriteResponse created = service.write(APP_KEY,
                orderRequest("SC-COST-5", "10", "idem-5"), "hash-5");

        SubcontractIssueWriteRequest req = issueRequest("issue-5", "MR-TEST-0005",
                List.of(new BigDecimal("4")));
        SubcontractIssueWriteRequest.Line second = new SubcontractIssueWriteRequest.Line();
        second.setMaterialId(COMPONENT_B);
        second.setQuantity(new BigDecimal("2"));
        req.getLines().add(second);

        SubcontractIssueWriteResponse res = service.issue(APP_KEY, created.getBizNo(), req, "ihash-5");

        assertEquals(2, res.getLines().size());
        assertEquals(1, res.getLines().get(0).getLineNo());
        assertEquals(COMPONENT_A, res.getLines().get(0).getMaterialId(), "第一行必须是请求第一行");
        assertEquals(0, new BigDecimal("40").compareTo(res.getLines().get(0).getCostAmount()));
        assertEquals(2, res.getLines().get(1).getLineNo());
        assertEquals(COMPONENT_B, res.getLines().get(1).getMaterialId(), "第二行不许串到第一行上");
        assertEquals(0, new BigDecimal("50").compareTo(res.getLines().get(1).getCostAmount()), "2 × 25 = 50");
        assertEquals(0, new BigDecimal("90").compareTo(res.getTotalCostAmount()));
    }

    // ------------------------------------------------------------------ 查询接口

    @Test
    @DisplayName("N6 issues(bizNo)：返回该委外单全部发料单，每张带行明细")
    void listIssuesReturnsAll() {
        SubcontractWriteResponse created = service.write(APP_KEY, orderRequest("SC-COST-6", "10", "idem-6"),
                "hash-6");
        service.issue(APP_KEY, created.getBizNo(),
                issueRequest("issue-6a", "MR-TEST-0006A", List.of(new BigDecimal("2"))), "ihash-6a");
        service.issue(APP_KEY, created.getBizNo(),
                issueRequest("issue-6b", "MR-TEST-0006B", List.of(new BigDecimal("3"))), "ihash-6b");

        List<SubcontractIssueView> issues = service.issues(created.getBizNo());
        assertEquals(2, issues.size(), "两次发料两张单");
        assertEquals(1, issues.get(0).getLines().size());
        assertEquals(1, issues.get(1).getLines().size());
        assertEquals(0, new BigDecimal("20").compareTo(issues.get(0).getLines().get(0).getCostAmount()));
        assertEquals(0, new BigDecimal("30").compareTo(issues.get(1).getLines().get(0).getCostAmount()));
        assertEquals("MR-TEST-0006A", issues.get(0).getExternalNo(), "按时间正序，先发的在前");
    }

    @Test
    @DisplayName("N7 无发料单的委外单：返回空数组，不抛错")
    void listIssuesEmpty() {
        SubcontractWriteResponse created = service.write(APP_KEY, orderRequest("SC-COST-7", "10", "idem-7"),
                "hash-7");
        List<SubcontractIssueView> issues = service.issues(created.getBizNo());
        assertNotNull(issues);
        assertTrue(issues.isEmpty());
    }

    @Test
    @DisplayName("N8 状态视图 components[].issuedAmount 等于该组件各发料行成本之和")
    void componentIssuedAmountAggregated() {
        SubcontractWriteResponse created = service.write(APP_KEY, orderRequest("SC-COST-8", "10", "idem-8"),
                "hash-8");
        service.issue(APP_KEY, created.getBizNo(),
                issueRequest("issue-8a", "MR-TEST-0008A", List.of(new BigDecimal("2"))), "ihash-8a");
        service.issue(APP_KEY, created.getBizNo(),
                issueRequest("issue-8b", "MR-TEST-0008B", List.of(new BigDecimal("3"))), "ihash-8b");

        SubcontractStatusView view = service.status(List.of("SC-COST-8")).get(0);
        BigDecimal onComponent = view.getItems().get(0).getComponents().get(0).getIssuedAmount();
        BigDecimal onLines = jdbc.queryForObject("SELECT COALESCE(SUM(it.cost_amount), 0) "
                + "FROM pur_subcontract_issue_item it JOIN pur_subcontract s ON s.id = it.subcontract_id "
                + "WHERE s.doc_no = ? AND it.material_id = ?", BigDecimal.class, created.getBizNo(), COMPONENT_A);

        assertEquals(0, new BigDecimal("50").compareTo(onComponent), "2 + 3 件 × 10");
        assertEquals(0, onLines.compareTo(onComponent), "两条路径必须同口径（回填后的交叉校验就靠它）");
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
        req.setRemark("M124 发料行成本 " + sourceRef);

        SubcontractWriteRequest.Item item = new SubcontractWriteRequest.Item();
        item.setMaterialId(FINISHED);
        item.setQuantity(new BigDecimal("60"));
        item.setUnitPrice(new BigDecimal("12.5"));
        List<SubcontractWriteRequest.Component> components = new ArrayList<>();
        components.add(component(COMPONENT_A, "1"));
        components.add(component(COMPONENT_B, "1"));
        item.setComponents(components);
        req.setItems(new ArrayList<>(List.of(item)));
        return req;
    }

    private SubcontractWriteRequest.Component component(Long materialId, String qtyPerUnit) {
        SubcontractWriteRequest.Component component = new SubcontractWriteRequest.Component();
        component.setMaterialId(materialId);
        component.setQtyPerUnit(new BigDecimal(qtyPerUnit));
        return component;
    }

    /** 首行固定 COMPONENT_A；externalNo 为 null 时不设置（模拟老客户端） */
    private SubcontractIssueWriteRequest issueRequest(String idemKey, String externalNo, List<BigDecimal> firstQty) {
        SubcontractIssueWriteRequest req = new SubcontractIssueWriteRequest();
        req.setIdempotencyKey(idemKey);
        req.setExternalNo(externalNo);
        req.setIssueDate(DATE);

        List<SubcontractIssueWriteRequest.Line> lines = new ArrayList<>();
        for (BigDecimal qty : firstQty) {
            SubcontractIssueWriteRequest.Line line = new SubcontractIssueWriteRequest.Line();
            line.setMaterialId(COMPONENT_A);
            line.setQuantity(qty);
            lines.add(line);
        }
        req.setLines(lines);
        return req;
    }

    private void seedStock(Long materialId, BigDecimal qty, BigDecimal unitCost) {
        if (stockQty(materialId).signum() == 0) {
            inventoryService.increase(materialId, WAREHOUSE, (String) null, qty, unitCost,
                    "OTHER_IN", "SEED", 884200L, "SEED-M124-" + materialId);
        }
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

    private int count(String sql, Object... args) {
        Integer count = jdbc.queryForObject(sql, Integer.class, args);
        return count == null ? 0 : count;
    }
}
