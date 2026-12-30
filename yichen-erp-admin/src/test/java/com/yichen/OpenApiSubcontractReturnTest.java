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
import com.yichen.openapi.dto.SubcontractReceiptWriteResponse;
import com.yichen.openapi.dto.SubcontractReceiptWriteRequest;
import com.yichen.openapi.dto.SubcontractReturnWriteRequest;
import com.yichen.openapi.dto.SubcontractReturnWriteResponse;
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
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M121 委外退料：外协厂没用完的组件退回我方仓库。
 *
 * <p>核心锁点三条：① 退料只走 ERP 委外退货单（{@code SCT} + {@code SUBCON_RET} + 借 1405/贷 1408），
 * 绝不再走普通反向入库（那会让 1408 永远挂着这批料）；② 可退量口径是
 * 「已发 − 已退 − 按已收货比例摊的已发量」，收货后自动收窄，且这一口径只有 ERP 一份；
 * ③ 退料要回减成品行的 {@code issued_component_amount}，否则收货会把退掉的料钱也摊进成品成本。</p>
 */
class OpenApiSubcontractReturnTest extends PostgresIntegrationTest {

    private static final Long FINISHED = 883311L;
    private static final Long COMPONENT = 883312L;
    private static final Long SUPPLIER = 883313L;
    private static final Long WAREHOUSE = 883314L;
    private static final String APP_KEY = "ak_subcontract_return_test";
    private static final LocalDate DATE = LocalDate.of(2099, 6, 1);

    @Autowired private OpenApiSubcontractService service;
    @Autowired private InventoryService inventoryService;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseSupplierMapper supplierMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("DELETE FROM pur_subcontract_return_item WHERE return_id IN (SELECT r.id FROM pur_subcontract_return r "
                + "WHERE r.subcontract_id IN (SELECT id FROM pur_subcontract WHERE supplier_id = ?))", SUPPLIER);
        jdbc.update("DELETE FROM pur_subcontract_return WHERE subcontract_id IN "
                + "(SELECT id FROM pur_subcontract WHERE supplier_id = ?)", SUPPLIER);
        jdbc.update("DELETE FROM pur_subcontract_receipt_item WHERE receipt_id IN (SELECT r.id FROM pur_subcontract_receipt r "
                + "WHERE r.subcontract_id IN (SELECT id FROM pur_subcontract WHERE supplier_id = ?))", SUPPLIER);
        jdbc.update("DELETE FROM pur_subcontract_receipt WHERE subcontract_id IN "
                + "(SELECT id FROM pur_subcontract WHERE supplier_id = ?)", SUPPLIER);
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

        material(FINISHED, "SC-RET-FG", "委外退料成品");
        material(COMPONENT, "SC-RET-CP", "委外退料组件");
        if (supplierMapper.selectById(SUPPLIER) == null) {
            BaseSupplier supplier = new BaseSupplier();
            supplier.setId(SUPPLIER);
            supplier.setCode("SC-RET-SUP");
            supplier.setName("委外退料供应商");
            supplier.setStatus("ENABLED");
            supplier.setDeleted(false);
            supplierMapper.insert(supplier);
        }
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse wh = new BaseWarehouse();
            wh.setId(WAREHOUSE);
            wh.setCode("SC-RET-WH");
            wh.setName("委外退料仓");
            wh.setStatus("ENABLED");
            wh.setDeleted(false);
            warehouseMapper.insert(wh);
        }
        if (stockQty(COMPONENT).signum() == 0) {
            inventoryService.increase(COMPONENT, WAREHOUSE, (String) null, new BigDecimal("100"), new BigDecimal("10"),
                    "OTHER_IN", "SEED", 883310L, "SEED-M121");
        }
    }

    // ------------------------------------------------------------------ 退料

    @Test
    @DisplayName("T1 退 2 件：SCT 单 + SUBCON_RET 流水 + 借1405/贷1408 20.00，组件已退 2 / 可退 8")
    void returnPostsSctDocAndCreditsSubco() {
        SubcontractWriteResponse created = service.write(APP_KEY, orderRequest("SC-RET-1", "10", "idem-1",
                new BigDecimal("12.5")), "hash-1");
        service.issue(APP_KEY, created.getBizNo(), issueRequest("issue-1", new BigDecimal("10")), "ihash-1");
        BigDecimal stockBefore = stockQty(COMPONENT);

        SubcontractReturnWriteResponse res = service.returnComponents(APP_KEY, created.getBizNo(),
                returnRequest("ret-1", new BigDecimal("2")), "rhash-1");

        assertEquals(created.getBizNo(), res.getBizNo());
        assertTrue(res.getReturnNo().startsWith("SCT"), "退货单号前缀应是 SCT：" + res.getReturnNo());
        assertEquals(latestReturnNo(created.getBizNo()), res.getReturnNo(), "回执必须是本次新建的那张");
        assertEquals(1, res.getPostedLines());
        // 组件库存 10.00/件：发 10 后 90，退 2 → 92；退货成本 10 × 2
        assertEquals(0, new BigDecimal("20").compareTo(res.getTotalCostAmount()), "单位成本 10 × 2");
        assertFalse(res.isIdempotent());
        assertEquals(0, stockBefore.add(new BigDecimal("2")).compareTo(stockQty(COMPONENT)), "组件库存回补 2");

        assertEquals(1, count("SELECT COUNT(*) FROM inv_transaction WHERE material_id = ? AND trans_type = 'SUBCON_RET'",
                COMPONENT), "只写一条 SUBCON_RET");
        assertEquals(0, count("SELECT COUNT(*) FROM inv_transaction WHERE material_id = ? AND trans_type = 'TRANSFER_IN'",
                COMPONENT), "不许走普通入库");
        assertEquals(1, count("SELECT COUNT(*) FROM fin_voucher WHERE biz_no = ?", res.getReturnNo()));
        assertEquals(2, count("SELECT COUNT(*) FROM fin_voucher_line l JOIN fin_voucher v ON v.id = l.voucher_id "
                + "WHERE v.biz_no = ?", res.getReturnNo()), "借 1405 / 贷 1408 两行");
        assertEquals(0, new BigDecimal("20").compareTo(jdbc.queryForObject(
                "SELECT debit_amount FROM fin_voucher_line l JOIN fin_voucher v ON v.id = l.voucher_id "
                        + "WHERE v.biz_no = ? AND l.debit_amount > 0", BigDecimal.class, res.getReturnNo())),
                "借方 1405 是退货成本 20");

        SubcontractReturnWriteResponse.ComponentState state = res.getComponents().get(0);
        assertEquals(COMPONENT, state.getMaterialId());
        assertEquals(0, new BigDecimal("10").compareTo(state.getIssuedQty()), "已发量是事实，不因退货回减");
        assertEquals(0, new BigDecimal("2").compareTo(state.getReturnedQty()));
        assertEquals(0, new BigDecimal("8").compareTo(state.getReturnableQty()), "10 − 2 − 0");
    }

    @Test
    @DisplayName("T2 超可退：10001 明确报可退量，不留退货单、库存不动")
    void overReturnRejected() {
        SubcontractWriteResponse created = service.write(APP_KEY, orderRequest("SC-RET-2", "10", "idem-2",
                new BigDecimal("12.5")), "hash-2");
        service.issue(APP_KEY, created.getBizNo(), issueRequest("issue-2", new BigDecimal("10")), "ihash-2");
        BigDecimal stockBefore = stockQty(COMPONENT);

        BusinessException e = assertThrows(BusinessException.class, () -> service.returnComponents(APP_KEY,
                created.getBizNo(), returnRequest("ret-2", new BigDecimal("11")), "rhash-2"));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("可退 10"), "报错要给出可退量：" + e.getMessage());
        assertEquals(0, stockBefore.compareTo(stockQty(COMPONENT)), "超退不许入库");
        assertEquals(0, count("SELECT COUNT(*) FROM pur_subcontract_return WHERE subcontract_id IN "
                + "(SELECT id FROM pur_subcontract WHERE supplier_id = ?)", SUPPLIER), "不留退货单");
    }

    @Test
    @DisplayName("T3 收货后可退量按已收比例收窄：发 6 收 4 → 可退 3.6，退 4 被拒、退 3 通过")
    void consumedAfterReceiptShrinksReturnable() {
        SubcontractWriteResponse created = service.write(APP_KEY, orderRequest("SC-RET-3", "10", "idem-3",
                new BigDecimal("12.5")), "hash-3");
        service.issue(APP_KEY, created.getBizNo(), issueRequest("issue-3", new BigDecimal("6")), "ihash-3");
        service.receive(APP_KEY, created.getBizNo(), receiptRequest("rcpt-3", new BigDecimal("4")), "rhash-3");

        // consumed = 已发 6 × 已收 4 ÷ 订单 10 = 2.4 → returnable = 6 − 0 − 2.4 = 3.6
        SubcontractStatusView.Component comp = service.status(List.of("SC-RET-3")).get(0)
                .getItems().get(0).getComponents().get(0);
        assertEquals(0, new BigDecimal("3.6").compareTo(comp.getReturnableQty()),
                "口径是「已发 × 收货比例」，不是「按已收件数」");

        BusinessException e = assertThrows(BusinessException.class, () -> service.returnComponents(APP_KEY,
                created.getBizNo(), returnRequest("ret-3a", new BigDecimal("4")), "rhash-3a"));
        assertTrue(e.getMessage().contains("可退 3.6"), e.getMessage());

        SubcontractReturnWriteResponse ok = service.returnComponents(APP_KEY, created.getBizNo(),
                returnRequest("ret-3b", new BigDecimal("3")), "rhash-3b");
        assertEquals(0, new BigDecimal("0.6").compareTo(ok.getComponents().get(0).getReturnableQty()),
                "退 3 后剩 0.6 可退");
    }

    @Test
    @DisplayName("T4 委外单不存在：404 语义")
    void orderMissingRejected() {
        BusinessException e = assertThrows(BusinessException.class, () -> service.returnComponents(APP_KEY,
                "SC-NOT-EXIST", returnRequest("ret-4", BigDecimal.ONE), "rhash-4"));
        assertEquals(ErrorCode.NOT_FOUND.getCode(), e.getCode());
    }

    @Test
    @DisplayName("T5 未审核（SUBMITTED）退料被拒：30002")
    void returnRequiresApproved() {
        SubcontractWriteResponse created = service.write(APP_KEY, orderRequest("SC-RET-5", "10", "idem-5",
                new BigDecimal("12.5")), "hash-5");
        service.issue(APP_KEY, created.getBizNo(), issueRequest("issue-5", new BigDecimal("10")), "ihash-5");
        jdbc.update("UPDATE pur_subcontract SET status = 'SUBMITTED' WHERE doc_no = ?", created.getBizNo());

        BusinessException e = assertThrows(BusinessException.class, () -> service.returnComponents(APP_KEY,
                created.getBizNo(), returnRequest("ret-5", BigDecimal.ONE), "rhash-5"));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e.getCode());
        assertEquals(0, count("SELECT COUNT(*) FROM pur_subcontract_return WHERE subcontract_id IN "
                + "(SELECT id FROM pur_subcontract WHERE supplier_id = ?)", SUPPLIER), "不留退货单");
    }

    @Test
    @DisplayName("T6 同幂等键重放：idempotent=true、SUBCON_RET 仍一条、单号相同")
    void sameReturnIdemKeyReplays() {
        SubcontractWriteResponse created = service.write(APP_KEY, orderRequest("SC-RET-6", "10", "idem-6",
                new BigDecimal("12.5")), "hash-6");
        service.issue(APP_KEY, created.getBizNo(), issueRequest("issue-6", new BigDecimal("10")), "ihash-6");

        SubcontractReturnWriteResponse first = service.returnComponents(APP_KEY, created.getBizNo(),
                returnRequest("ret-6", new BigDecimal("2")), "rhash-6");
        SubcontractReturnWriteResponse again = service.returnComponents(APP_KEY, created.getBizNo(),
                returnRequest("ret-6", new BigDecimal("2")), "rhash-6");

        assertTrue(again.isIdempotent());
        assertEquals(first.getReturnNo(), again.getReturnNo());
        assertEquals(1, count("SELECT COUNT(*) FROM inv_transaction WHERE material_id = ? AND trans_type = 'SUBCON_RET'",
                COMPONENT), "重放不能重复入库");
        assertEquals(1, count("SELECT COUNT(*) FROM pur_subcontract_return WHERE subcontract_id IN "
                + "(SELECT id FROM pur_subcontract WHERE supplier_id = ?)", SUPPLIER));
    }

    @Test
    @DisplayName("T7 同幂等键不同数量：40001，不静默多退")
    void sameReturnIdemKeyDifferentBodyConflicts() {
        SubcontractWriteResponse created = service.write(APP_KEY, orderRequest("SC-RET-7", "10", "idem-7",
                new BigDecimal("12.5")), "hash-7");
        service.issue(APP_KEY, created.getBizNo(), issueRequest("issue-7", new BigDecimal("10")), "ihash-7");
        service.returnComponents(APP_KEY, created.getBizNo(), returnRequest("ret-7", new BigDecimal("2")), "rhash-7a");

        BusinessException e = assertThrows(BusinessException.class, () -> service.returnComponents(APP_KEY,
                created.getBizNo(), returnRequest("ret-7", new BigDecimal("3")), "rhash-7b"));
        assertEquals(ErrorCode.IDEMPOTENCY_CONFLICT.getCode(), e.getCode());
        assertEquals(1, count("SELECT COUNT(*) FROM pur_subcontract_return WHERE subcontract_id IN "
                + "(SELECT id FROM pur_subcontract WHERE supplier_id = ?)", SUPPLIER));
    }

    @Test
    @DisplayName("T8 物料不在本单：10001 委外单没有该物料的组件行")
    void unknownComponentRejected() {
        SubcontractWriteResponse created = service.write(APP_KEY, orderRequest("SC-RET-8", "10", "idem-8",
                new BigDecimal("12.5")), "hash-8");

        SubcontractReturnWriteRequest req = returnRequest("ret-8", BigDecimal.ONE);
        req.getLines().get(0).setMaterialId(FINISHED);
        BusinessException e = assertThrows(BusinessException.class,
                () -> service.returnComponents(APP_KEY, created.getBizNo(), req, "rhash-8"));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("没有物料"), e.getMessage());
    }

    @Test
    @DisplayName("T9 数量 ≤ 0 / 空明细：10001")
    void nonPositiveQuantityRejected() {
        SubcontractWriteResponse created = service.write(APP_KEY, orderRequest("SC-RET-9", "10", "idem-9",
                new BigDecimal("12.5")), "hash-9");
        service.issue(APP_KEY, created.getBizNo(), issueRequest("issue-9", new BigDecimal("10")), "ihash-9");

        assertEquals(ErrorCode.PARAM_ERROR.getCode(), assertThrows(BusinessException.class,
                () -> service.returnComponents(APP_KEY, created.getBizNo(),
                        returnRequest("ret-9a", BigDecimal.ZERO), "rhash-9a")).getCode());
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), assertThrows(BusinessException.class,
                () -> service.returnComponents(APP_KEY, created.getBizNo(),
                        returnRequest("ret-9b", new BigDecimal("-1")), "rhash-9b")).getCode());

        SubcontractReturnWriteRequest empty = returnRequest("ret-9c", BigDecimal.ONE);
        empty.setLines(new ArrayList<>());
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), assertThrows(BusinessException.class,
                () -> service.returnComponents(APP_KEY, created.getBizNo(), empty, "rhash-9c")).getCode());
    }

    @Test
    @DisplayName("T11 退料后收货：料钱按「含退货的发料总额」摊满，1408 不留残额（旧口径只摊 2/3）")
    void receiptAllocatesFullComponentCostAfterReturn() {
        SubcontractWriteResponse created = service.write(APP_KEY, orderRequest("SC-RET-11", "6", "idem-11",
                new BigDecimal("12.5")), "hash-11");
        // 发 6（组件单价 10 → 60），退 2（-20），现场只剩 4 件料
        service.issue(APP_KEY, created.getBizNo(), issueRequest("issue-11", new BigDecimal("6")), "ihash-11");
        service.returnComponents(APP_KEY, created.getBizNo(),
                returnRequest("ret-11", new BigDecimal("2")), "rhash-11");

        SubcontractReceiptWriteResponse receipt = service.receive(APP_KEY, created.getBizNo(),
                receiptRequest("rcpt-11", new BigDecimal("4")), "rehash-11");

        assertEquals(0, new BigDecimal("40").compareTo(receipt.getComponentCostAmount()),
                "4 件成品该摊 4 × 10 = 40（已退的 20 也是这批成品的料钱，只是退出去过）");
        Map<String, Object> item = jdbc.queryForMap("SELECT issued_component_amount, returned_component_amount, "
                + "received_component_amount FROM pur_subcontract_item WHERE subcontract_id = "
                + "(SELECT id FROM pur_subcontract WHERE doc_no = ?)", created.getBizNo());
        assertEquals(0, new BigDecimal("40").compareTo((BigDecimal) item.get("issued_component_amount")));
        assertEquals(0, new BigDecimal("20").compareTo((BigDecimal) item.get("returned_component_amount")),
                "退货金额要单独累计，否则摊料钱时无从得知「本来该摊多少」");
        assertEquals(0, new BigDecimal("40").compareTo((BigDecimal) item.get("received_component_amount")),
                "1408 应清零：料已全部随成品转出，再挂 13.33 就是资产虚增");
    }

    @Test
    @DisplayName("T10 查询视图暴露 returnedQty / returnableQty，且退料后与回执一致")
    void statusExposesReturnedAndReturnable() {
        SubcontractWriteResponse created = service.write(APP_KEY, orderRequest("SC-RET-10", "10", "idem-10",
                new BigDecimal("12.5")), "hash-10");
        service.issue(APP_KEY, created.getBizNo(), issueRequest("issue-10", new BigDecimal("10")), "ihash-10");

        SubcontractStatusView.Component before = service.status(List.of("SC-RET-10")).get(0)
                .getItems().get(0).getComponents().get(0);
        assertEquals(0, BigDecimal.ZERO.compareTo(before.getReturnedQty()));
        assertEquals(0, new BigDecimal("10").compareTo(before.getReturnableQty()));

        SubcontractReturnWriteResponse res = service.returnComponents(APP_KEY, created.getBizNo(),
                returnRequest("ret-10", new BigDecimal("4")), "rhash-10");

        SubcontractStatusView.Component after = service.status(List.of("SC-RET-10")).get(0)
                .getItems().get(0).getComponents().get(0);
        assertEquals(0, new BigDecimal("4").compareTo(after.getReturnedQty()));
        assertEquals(0, new BigDecimal("6").compareTo(after.getReturnableQty()));
        // 回执与查询视图必须是同一个数（同一口径只算一处）
        assertEquals(0, after.getReturnedQty().compareTo(res.getComponents().get(0).getReturnedQty()));
        assertEquals(0, after.getReturnableQty().compareTo(res.getComponents().get(0).getReturnableQty()));
    }

    // ------------------------------------------------------------------ 夹具

    private SubcontractWriteRequest orderRequest(String externalNo, String quantity, String idemKey,
                                                 BigDecimal unitPrice) {
        SubcontractWriteRequest req = new SubcontractWriteRequest();
        req.setIdempotencyKey(idemKey);
        req.setExternalNo(externalNo);
        req.setSourceRef("WO-M121");
        req.setSupplierId(SUPPLIER);
        req.setWarehouseId(WAREHOUSE);
        req.setSubcontractDate(DATE);
        req.setRemark("M121 委外退料 " + externalNo);

        SubcontractWriteRequest.Item item = new SubcontractWriteRequest.Item();
        item.setMaterialId(FINISHED);
        item.setQuantity(new BigDecimal(quantity));
        item.setUnitPrice(unitPrice);
        SubcontractWriteRequest.Component component = new SubcontractWriteRequest.Component();
        component.setMaterialId(COMPONENT);
        component.setQtyPerUnit(BigDecimal.ONE);
        item.setComponents(new ArrayList<>(List.of(component)));
        req.setItems(new ArrayList<>(List.of(item)));
        return req;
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

    private SubcontractReceiptWriteRequest receiptRequest(String idemKey, BigDecimal quantity) {
        SubcontractReceiptWriteRequest req = new SubcontractReceiptWriteRequest();
        req.setIdempotencyKey(idemKey);
        req.setReceiptDate(DATE);
        SubcontractReceiptWriteRequest.Line line = new SubcontractReceiptWriteRequest.Line();
        line.setMaterialId(FINISHED);
        line.setQuantity(quantity);
        req.setLines(new ArrayList<>(List.of(line)));
        return req;
    }

    private SubcontractReturnWriteRequest returnRequest(String idemKey, BigDecimal quantity) {
        SubcontractReturnWriteRequest req = new SubcontractReturnWriteRequest();
        req.setIdempotencyKey(idemKey);
        req.setReturnDate(DATE);
        SubcontractReturnWriteRequest.Line line = new SubcontractReturnWriteRequest.Line();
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

    private String latestReturnNo(String bizNo) {
        return jdbc.queryForObject("SELECT r.doc_no FROM pur_subcontract_return r "
                + "JOIN pur_subcontract s ON s.id = r.subcontract_id "
                + "WHERE s.doc_no = ? ORDER BY r.id DESC LIMIT 1", String.class, bizNo);
    }

    private int count(String sql, Object... args) {
        Integer count = jdbc.queryForObject(sql, Integer.class, args);
        return count == null ? 0 : count;
    }
}
