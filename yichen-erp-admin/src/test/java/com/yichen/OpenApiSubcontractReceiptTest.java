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
import com.yichen.openapi.dto.SubcontractReceiptWriteRequest;
import com.yichen.openapi.dto.SubcontractReceiptWriteResponse;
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
 * M120 委外收货：ERP 是唯一入库点（{@code SUBCON_IN}），MES 完工入库按已收量扣减。
 *
 * <p>核心锁点三条：① 收货只写 {@code SUBCON_IN} 与一条收货单，不许再叠 {@code MES_IN}；
 * ② 料钱按「已发料金额 × 本次/订单」摊、末次收货吸尾差（料钱不能留残余挂在 1408）；
 * ③ 应付只对加工费生成，加工费为 0 时不生成（AGENTS 坑 35/60）。</p>
 */
class OpenApiSubcontractReceiptTest extends PostgresIntegrationTest {

    private static final Long FINISHED = 883301L;
    private static final Long COMPONENT = 883302L;
    private static final Long SUPPLIER = 883303L;
    private static final Long WAREHOUSE = 883304L;
    private static final String APP_KEY = "ak_subcontract_receipt_test";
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

        material(FINISHED, "SC-RCPT-FG", "委外收货成品");
        material(COMPONENT, "SC-RCPT-CP", "委外收货组件");
        if (supplierMapper.selectById(SUPPLIER) == null) {
            BaseSupplier supplier = new BaseSupplier();
            supplier.setId(SUPPLIER);
            supplier.setCode("SC-RCPT-SUP");
            supplier.setName("委外收货供应商");
            supplier.setStatus("ENABLED");
            supplier.setDeleted(false);
            supplierMapper.insert(supplier);
        }
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse wh = new BaseWarehouse();
            wh.setId(WAREHOUSE);
            wh.setCode("SC-RCPT-WH");
            wh.setName("委外收货仓");
            wh.setStatus("ENABLED");
            wh.setDeleted(false);
            warehouseMapper.insert(wh);
        }
        // 组件库存 100 @ 10.00：走真实入库，发料成本才真实（收货料钱来自已发料金额）
        if (stockQty(COMPONENT).signum() == 0) {
            inventoryService.increase(COMPONENT, WAREHOUSE, (String) null, new BigDecimal("100"), new BigDecimal("10"),
                    "OTHER_IN", "SEED", 883300L, "SEED-M120");
        }
    }

    // ------------------------------------------------------------------ 收货

    @Test
    @DisplayName("T1 收货成功：SUBCON_IN 一条、料钱 40 + 加工费 50、凭证三行、应付只加工费")
    void receivePostsSubcontractIn() {
        SubcontractWriteResponse created = service.write(APP_KEY, orderRequest("SC-RCPT-1", "10", "idem-1",
                new BigDecimal("12.5"), BigDecimal.ONE), "hash-1");
        // 组件需求 10（每件成品 1 个），先全发（成本 100）；收 4 件属非末次 → 按订单比例摊 100 × 4 / 10 = 40
        service.issue(APP_KEY, created.getBizNo(), issueRequest("issue-1", new BigDecimal("10")), "ihash-1");

        SubcontractReceiptWriteResponse res = service.receive(APP_KEY, created.getBizNo(),
                receiptRequest("rcpt-1", new BigDecimal("4")), "rhash-1");

        assertEquals(created.getBizNo(), res.getBizNo());
        assertTrue(res.getReceiptNo().startsWith("SCR"), "收货单号前缀应是 SCR：" + res.getReceiptNo());
        assertEquals(latestReceiptNo(created.getBizNo()), res.getReceiptNo(), "回执必须是本次新建的那张");
        assertEquals(1, res.getPostedLines());
        assertEquals(0, new BigDecimal("40").compareTo(res.getComponentCostAmount()),
                "非末次按订单比例摊：已发料 100 × 本次 4 / 订单 10 = 40（尾差 60 留给末次）");
        assertEquals(0, new BigDecimal("50").compareTo(res.getProcessingAmount()), "4 × 12.5 = 50");
        assertEquals(0, new BigDecimal("90").compareTo(res.getTotalAmount()), "40 + 50");
        assertFalse(res.isIdempotent());

        assertEquals(1, count("SELECT COUNT(*) FROM inv_transaction WHERE material_id = ? AND trans_type = 'SUBCON_IN'",
                FINISHED), "成品只写一条 SUBCON_IN");
        assertEquals(0, count("SELECT COUNT(*) FROM inv_transaction WHERE material_id = ? AND trans_type = 'MES_IN'",
                FINISHED), "委外收货不许再写 MES_IN（会双入账）");
        assertEquals(0, new BigDecimal("4").compareTo(stockQty(FINISHED)), "成品库存 +4");
        assertEquals(1, count("SELECT COUNT(*) FROM fin_voucher WHERE biz_no = ?", res.getReceiptNo()));
        assertEquals(3, count("SELECT COUNT(*) FROM fin_voucher_line l JOIN fin_voucher v ON v.id = l.voucher_id "
                + "WHERE v.biz_no = ?", res.getReceiptNo()), "借 1405 / 贷 1408 / 贷 2202 三行");
        assertEquals(1, count("SELECT COUNT(*) FROM fin_payable WHERE biz_no = ?", res.getReceiptNo()), "加工费一条应付");
        assertEquals(0, new BigDecimal("50").compareTo(jdbc.queryForObject(
                "SELECT amount FROM fin_payable WHERE biz_no = ?", BigDecimal.class, res.getReceiptNo())),
                "应付金额只含加工费，不含料钱");

        SubcontractStatusView.Item item = service.status(List.of("SC-RCPT-1")).get(0).getItems().get(0);
        assertEquals(0, new BigDecimal("4").compareTo(item.getReceivedQty()));
        assertEquals(0, new BigDecimal("6").compareTo(item.getPendingQty()), "10 − 4");
    }

    @Test
    @DisplayName("T2 分两次收 4 + 6：末次吸尾差，料钱合计正好等于已发料金额")
    void receiveTwiceAbsorbsRemainder() {
        SubcontractWriteResponse created = service.write(APP_KEY, orderRequest("SC-RCPT-2", "10", "idem-2",
                new BigDecimal("12.5"), BigDecimal.ONE), "hash-2");
        // 10 件组件全发完（成本 100）
        service.issue(APP_KEY, created.getBizNo(), issueRequest("issue-2", new BigDecimal("10")), "ihash-2");

        SubcontractReceiptWriteResponse first = service.receive(APP_KEY, created.getBizNo(),
                receiptRequest("rcpt-2a", new BigDecimal("4")), "rhash-2a");
        SubcontractReceiptWriteResponse second = service.receive(APP_KEY, created.getBizNo(),
                receiptRequest("rcpt-2b", new BigDecimal("6")), "rhash-2b");

        assertEquals(0, new BigDecimal("40").compareTo(first.getComponentCostAmount()), "100 × 4 / 10 = 40");
        assertEquals(0, new BigDecimal("60").compareTo(second.getComponentCostAmount()), "末次收尾差：100 − 40 = 60");
        assertEquals(0, new BigDecimal("100").compareTo(first.getComponentCostAmount().add(second.getComponentCostAmount())),
                "料钱合计正好摊完，1408 不留残余");
        assertNotEquals(first.getReceiptNo(), second.getReceiptNo());
        SubcontractStatusView.Item item = service.status(List.of("SC-RCPT-2")).get(0).getItems().get(0);
        assertEquals(0, new BigDecimal("10").compareTo(item.getReceivedQty()));
        assertEquals(0, BigDecimal.ZERO.compareTo(item.getPendingQty()));
    }

    @Test
    @DisplayName("T3 超收：10001 超出待收量，不留收货单、库存不动")
    void overReceiveRejected() {
        SubcontractWriteResponse created = service.write(APP_KEY, orderRequest("SC-RCPT-3", "10", "idem-3",
                new BigDecimal("12.5"), BigDecimal.ONE), "hash-3");
        service.issue(APP_KEY, created.getBizNo(), issueRequest("issue-3", new BigDecimal("10")), "ihash-3");
        service.receive(APP_KEY, created.getBizNo(), receiptRequest("rcpt-3a", new BigDecimal("4")), "rhash-3a");
        BigDecimal stockBefore = stockQty(FINISHED);

        BusinessException e = assertThrows(BusinessException.class, () -> service.receive(APP_KEY, created.getBizNo(),
                receiptRequest("rcpt-3b", new BigDecimal("7")), "rhash-3b"));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("还可收 6"), e.getMessage());
        assertEquals(0, stockBefore.compareTo(stockQty(FINISHED)), "超收不许入库");
        assertEquals(1, count("SELECT COUNT(*) FROM pur_subcontract_receipt WHERE subcontract_id IN "
                + "(SELECT id FROM pur_subcontract WHERE supplier_id = ?)", SUPPLIER), "不留第二张收货单");
    }

    @Test
    @DisplayName("T4 委外单不存在：404 语义")
    void orderMissingRejected() {
        BusinessException e = assertThrows(BusinessException.class, () -> service.receive(APP_KEY, "SC-NOT-EXIST",
                receiptRequest("rcpt-4", BigDecimal.ONE), "rhash-4"));
        assertEquals(ErrorCode.NOT_FOUND.getCode(), e.getCode());
    }

    @Test
    @DisplayName("T5 未审核（SUBMITTED）收货被拒：30002")
    void receiveRequiresApproved() {
        SubcontractWriteResponse created = service.write(APP_KEY, orderRequest("SC-RCPT-5", "10", "idem-5",
                new BigDecimal("12.5"), BigDecimal.ONE), "hash-5");
        jdbc.update("UPDATE pur_subcontract SET status = 'SUBMITTED' WHERE doc_no = ?", created.getBizNo());

        BusinessException e = assertThrows(BusinessException.class, () -> service.receive(APP_KEY, created.getBizNo(),
                receiptRequest("rcpt-5", BigDecimal.ONE), "rhash-5"));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e.getCode());
        assertEquals(0, count("SELECT COUNT(*) FROM pur_subcontract_receipt WHERE subcontract_id IN "
                + "(SELECT id FROM pur_subcontract WHERE supplier_id = ?)", SUPPLIER), "不留收货单");
    }

    @Test
    @DisplayName("T6 同幂等键重放：idempotent=true、SUBCON_IN 仍一条、单号相同")
    void sameReceiptIdemKeyReplays() {
        SubcontractWriteResponse created = service.write(APP_KEY, orderRequest("SC-RCPT-6", "10", "idem-6",
                new BigDecimal("12.5"), BigDecimal.ONE), "hash-6");
        service.issue(APP_KEY, created.getBizNo(), issueRequest("issue-6", new BigDecimal("10")), "ihash-6");

        SubcontractReceiptWriteResponse first = service.receive(APP_KEY, created.getBizNo(),
                receiptRequest("rcpt-6", new BigDecimal("4")), "rhash-6");
        SubcontractReceiptWriteResponse again = service.receive(APP_KEY, created.getBizNo(),
                receiptRequest("rcpt-6", new BigDecimal("4")), "rhash-6");

        assertTrue(again.isIdempotent());
        assertEquals(first.getReceiptNo(), again.getReceiptNo());
        assertEquals(1, count("SELECT COUNT(*) FROM inv_transaction WHERE material_id = ? AND trans_type = 'SUBCON_IN'",
                FINISHED));
        assertEquals(1, count("SELECT COUNT(*) FROM pur_subcontract_receipt WHERE subcontract_id IN "
                + "(SELECT id FROM pur_subcontract WHERE supplier_id = ?)", SUPPLIER));
    }

    @Test
    @DisplayName("T7 同幂等键不同数量：40001，不静默多收")
    void sameReceiptIdemKeyDifferentBodyConflicts() {
        SubcontractWriteResponse created = service.write(APP_KEY, orderRequest("SC-RCPT-7", "10", "idem-7",
                new BigDecimal("12.5"), BigDecimal.ONE), "hash-7");
        service.issue(APP_KEY, created.getBizNo(), issueRequest("issue-7", new BigDecimal("10")), "ihash-7");
        service.receive(APP_KEY, created.getBizNo(), receiptRequest("rcpt-7", new BigDecimal("4")), "rhash-7a");

        BusinessException e = assertThrows(BusinessException.class, () -> service.receive(APP_KEY, created.getBizNo(),
                receiptRequest("rcpt-7", new BigDecimal("5")), "rhash-7b"));
        assertEquals(ErrorCode.IDEMPOTENCY_CONFLICT.getCode(), e.getCode());
        assertEquals(1, count("SELECT COUNT(*) FROM pur_subcontract_receipt WHERE subcontract_id IN "
                + "(SELECT id FROM pur_subcontract WHERE supplier_id = ?)", SUPPLIER));
    }

    @Test
    @DisplayName("T8 加工费单价 0：凭证只有两行、不生成应付")
    void zeroProcessingPriceSkipsPayable() {
        SubcontractWriteResponse created = service.write(APP_KEY, orderRequest("SC-RCPT-8", "10", "idem-8",
                BigDecimal.ZERO, BigDecimal.ONE), "hash-8");
        service.issue(APP_KEY, created.getBizNo(), issueRequest("issue-8", new BigDecimal("10")), "ihash-8");

        SubcontractReceiptWriteResponse res = service.receive(APP_KEY, created.getBizNo(),
                receiptRequest("rcpt-8", new BigDecimal("10")), "rhash-8");

        assertEquals(0, BigDecimal.ZERO.compareTo(res.getProcessingAmount()));
        assertEquals(2, count("SELECT COUNT(*) FROM fin_voucher_line l JOIN fin_voucher v ON v.id = l.voucher_id "
                + "WHERE v.biz_no = ?", res.getReceiptNo()), "无加工费时只有借 1405 / 贷 1408 两行");
        assertEquals(0, count("SELECT COUNT(*) FROM fin_payable WHERE biz_no = ?", res.getReceiptNo()),
                "加工费为 0 不生成应付（坑 60：0 元应付既还不了款也挂零）");
    }

    @Test
    @DisplayName("T9 数量 ≤ 0：10001")
    void nonPositiveQuantityRejected() {
        SubcontractWriteResponse created = service.write(APP_KEY, orderRequest("SC-RCPT-9", "10", "idem-9",
                new BigDecimal("12.5"), BigDecimal.ONE), "hash-9");

        assertEquals(ErrorCode.PARAM_ERROR.getCode(), assertThrows(BusinessException.class,
                () -> service.receive(APP_KEY, created.getBizNo(), receiptRequest("rcpt-9a", BigDecimal.ZERO),
                        "rhash-9a")).getCode());
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), assertThrows(BusinessException.class,
                () -> service.receive(APP_KEY, created.getBizNo(), receiptRequest("rcpt-9b", new BigDecimal("-1")),
                        "rhash-9b")).getCode());

        SubcontractReceiptWriteRequest empty = receiptRequest("rcpt-9c", BigDecimal.ONE);
        empty.setLines(new ArrayList<>());
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), assertThrows(BusinessException.class,
                () -> service.receive(APP_KEY, created.getBizNo(), empty, "rhash-9c")).getCode());
    }

    @Test
    @DisplayName("T10 物料不在本单：10001 该委外单没有这个成品行")
    void unknownMaterialRejected() {
        SubcontractWriteResponse created = service.write(APP_KEY, orderRequest("SC-RCPT-10", "10", "idem-10",
                new BigDecimal("12.5"), BigDecimal.ONE), "hash-10");

        SubcontractReceiptWriteRequest req = receiptRequest("rcpt-10", BigDecimal.ONE);
        req.getLines().get(0).setMaterialId(COMPONENT);
        BusinessException e = assertThrows(BusinessException.class,
                () -> service.receive(APP_KEY, created.getBizNo(), req, "rhash-10"));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("没有这个成品行"), e.getMessage());
    }

    // ------------------------------------------------------------------ 夹具

    private SubcontractWriteRequest orderRequest(String externalNo, String quantity, String idemKey,
                                                 BigDecimal unitPrice, BigDecimal qtyPerUnit) {
        SubcontractWriteRequest req = new SubcontractWriteRequest();
        req.setIdempotencyKey(idemKey);
        req.setExternalNo(externalNo);
        req.setSourceRef("WO-M120");
        req.setSupplierId(SUPPLIER);
        req.setWarehouseId(WAREHOUSE);
        req.setSubcontractDate(DATE);
        req.setRemark("M120 委外收货 " + externalNo);

        SubcontractWriteRequest.Item item = new SubcontractWriteRequest.Item();
        item.setMaterialId(FINISHED);
        item.setQuantity(new BigDecimal(quantity));
        item.setUnitPrice(unitPrice);
        SubcontractWriteRequest.Component component = new SubcontractWriteRequest.Component();
        component.setMaterialId(COMPONENT);
        component.setQtyPerUnit(qtyPerUnit);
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

    private String latestReceiptNo(String bizNo) {
        return jdbc.queryForObject("SELECT r.doc_no FROM pur_subcontract_receipt r "
                + "JOIN pur_subcontract s ON s.id = r.subcontract_id "
                + "WHERE s.doc_no = ? ORDER BY r.id DESC LIMIT 1", String.class, bizNo);
    }

    private int count(String sql, Object... args) {
        Integer count = jdbc.queryForObject(sql, Integer.class, args);
        return count == null ? 0 : count;
    }
}
