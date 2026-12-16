package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.common.BusinessException;
import com.yichen.framework.config.TenantContext;
import com.yichen.openapi.dto.RequisitionProgressView;
import com.yichen.openapi.dto.RequisitionWriteRequest;
import com.yichen.openapi.dto.RequisitionWriteResponse;
import com.yichen.openapi.service.OpenApiQueryService;
import com.yichen.openapi.service.OpenApiRequisitionService;
import com.yichen.purchase.dto.PurchaseRequisitionRequest;
import com.yichen.purchase.dto.PurchaseRequisitionResponse;
import com.yichen.purchase.dto.RequisitionConvertRequest;
import com.yichen.purchase.entity.PurchaseOrder;
import com.yichen.purchase.entity.PurchaseRequisition;
import com.yichen.purchase.entity.PurchaseRequisitionItem;
import com.yichen.purchase.mapper.PurchaseRequisitionItemMapper;
import com.yichen.purchase.dto.PurchaseOrderRequest;
import com.yichen.purchase.service.PurchaseOrderService;
import com.yichen.purchase.service.PurchaseRequisitionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M11-B 采购申请（请购单）：状态机、转采购订单、开放平台推送与幂等。
 *
 * <p>口径：请购单回答「要不要买、要多少」，不带供应商；转 PO 时才指定供应商；
 * MES 推送的系统单直接落 SUBMITTED（系统提的单不需要人再点一次提交）。
 */
@SpringBootTest
@ActiveProfiles("test")
class PurchaseRequisitionTest {

    private static final Long MATERIAL_A = 880301L;
    private static final Long MATERIAL_B = 880302L;
    private static final Long SUPPLIER = 880303L;
    private static final Long SUPPLIER_2 = 880304L;
    private static final String APP_KEY = "ak_requisition_test";

    @Autowired private PurchaseRequisitionService service;
    @Autowired private PurchaseOrderService orderService;
    @Autowired private OpenApiRequisitionService openApiService;
    @Autowired private OpenApiQueryService queryService;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseSupplierMapper supplierMapper;
    @Autowired private PurchaseRequisitionItemMapper itemMapper;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("DELETE FROM pur_requisition_item WHERE material_id IN (?,?)", MATERIAL_A, MATERIAL_B);
        jdbc.update("DELETE FROM pur_requisition WHERE doc_no LIKE 'PR%'");
        jdbc.update("DELETE FROM purchase_order_item WHERE material_id IN (?,?)", MATERIAL_A, MATERIAL_B);
        jdbc.update("DELETE FROM purchase_order WHERE supplier_id IN (?,?)", SUPPLIER, SUPPLIER_2);
        // 默认供应商按用例设置，先清空保证隔离
        jdbc.update("UPDATE base_material SET default_supplier_id = NULL WHERE id IN (?,?)", MATERIAL_A, MATERIAL_B);
        jdbc.update("DELETE FROM sys_open_idempotency WHERE app_key = ?", APP_KEY);

        // A 主数据价 9.90（转单时行价 2 应优先），B 主数据价 3.20（行价为空时兜底）
        upsertMaterial(MATERIAL_A, "REQ-MAT-A", "请购测试物料A", new BigDecimal("9.90"));
        upsertMaterial(MATERIAL_B, "REQ-MAT-B", "请购测试物料B", new BigDecimal("3.20"));
        if (supplierMapper.selectById(SUPPLIER) == null) {
            BaseSupplier supplier = new BaseSupplier();
            supplier.setId(SUPPLIER);
            supplier.setCode("REQ-SUP");
            supplier.setName("请购测试供应商");
            supplier.setStatus("ENABLED");
            supplier.setDeleted(false);
            supplierMapper.insert(supplier);
        }
        if (supplierMapper.selectById(SUPPLIER_2) == null) {
            BaseSupplier supplier = new BaseSupplier();
            supplier.setId(SUPPLIER_2);
            supplier.setCode("REQ-SUP2");
            supplier.setName("请购测试供应商2");
            supplier.setStatus("ENABLED");
            supplier.setDeleted(false);
            supplierMapper.insert(supplier);
        }
    }

    private void upsertMaterial(Long id, String code, String name, BigDecimal purchasePrice) {
        if (materialMapper.selectById(id) != null) {
            return;
        }
        BaseMaterial material = new BaseMaterial();
        material.setId(id);
        material.setCode(code);
        material.setName(name);
        material.setUnit("PCS");
        material.setPurchasePrice(purchasePrice);
        material.setStatus("ENABLED");
        material.setDeleted(false);
        materialMapper.insert(material);
    }

    private PurchaseRequisitionRequest request(BigDecimal qtyA, BigDecimal priceA,
                                               BigDecimal qtyB, BigDecimal priceB) {
        PurchaseRequisitionRequest req = new PurchaseRequisitionRequest();
        req.setRemark("测试请购");
        List<PurchaseRequisitionRequest.Item> items = new ArrayList<>();
        items.add(line(MATERIAL_A, qtyA, priceA));
        if (qtyB != null) {
            items.add(line(MATERIAL_B, qtyB, priceB));
        }
        req.setItems(items);
        return req;
    }

    private PurchaseRequisitionRequest.Item line(Long materialId, BigDecimal qty, BigDecimal price) {
        PurchaseRequisitionRequest.Item item = new PurchaseRequisitionRequest.Item();
        item.setMaterialId(materialId);
        item.setQuantity(qty);
        item.setPrice(price);
        return item;
    }

    @Test
    @DisplayName("人工建单：草稿 + PR 单号 + 行金额与合计")
    void createDraft() {
        PurchaseRequisition requisition = service.create(
                request(new BigDecimal("10"), new BigDecimal("2"), new BigDecimal("5"), null));

        assertEquals("DRAFT", requisition.getStatus());
        assertEquals("MANUAL", requisition.getSourceType());
        assertTrue(requisition.getDocNo().startsWith("PR"));
        assertEquals(0, new BigDecimal("20").compareTo(requisition.getTotalAmount()));

        PurchaseRequisitionResponse detail = service.detail(requisition.getId());
        assertEquals(2, detail.getItems().size());
        assertEquals(2, detail.getMaterials().size());
        assertEquals(0, new BigDecimal("20").compareTo(detail.getItems().get(0).getAmount()));
        assertEquals(0, BigDecimal.ZERO.compareTo(detail.getItems().get(1).getAmount()));
    }

    @Test
    @DisplayName("状态机：必须提交后才能审批，审批后转采购订单并回链")
    void approveAndConvert() {
        PurchaseRequisition requisition = service.create(
                request(new BigDecimal("10"), new BigDecimal("2"), new BigDecimal("5"), new BigDecimal("1")));

        BusinessException early = assertThrows(BusinessException.class, () -> service.approve(requisition.getId()));
        assertEquals(30002, early.getCode());

        service.submit(requisition.getId());
        service.approve(requisition.getId());
        PurchaseRequisition approved = service.detail(requisition.getId()).getRequisition();
        assertEquals("APPROVED", approved.getStatus());
        assertNotNull(approved.getAuditTime());

        PurchaseOrder order = service.convert(requisition.getId(), SUPPLIER);
        assertEquals(SUPPLIER, order.getSupplierId());
        assertEquals(2, jdbc.queryForObject(
                "SELECT COUNT(*) FROM purchase_order_item WHERE order_id = ?", Integer.class, order.getId()));

        PurchaseRequisition converted = service.detail(requisition.getId()).getRequisition();
        assertEquals("CONVERTED", converted.getStatus());
        assertEquals(order.getId(), converted.getConvertedOrderId());
        assertEquals(order.getDocNo(), converted.getConvertedOrderNo());
        assertNotNull(converted.getConvertTime());

        // 重复转单必须拦住，否则一次请购会生成两张订单
        BusinessException again = assertThrows(BusinessException.class,
                () -> service.convert(requisition.getId(), SUPPLIER));
        assertEquals(30002, again.getCode());
    }

    @Test
    @DisplayName("转单单价：行价优先，缺失回退物料采购价，再无则 0")
    void convertPriceFallback() {
        PurchaseRequisition requisition = service.create(
                request(new BigDecimal("10"), new BigDecimal("2"), new BigDecimal("5"), null));
        service.submit(requisition.getId());
        service.approve(requisition.getId());
        PurchaseOrder order = service.convert(requisition.getId(), SUPPLIER);

        Map<Long, BigDecimal> prices = jdbc.query(
                "SELECT material_id, price FROM purchase_order_item WHERE order_id = ?",
                rs -> {
                    Map<Long, BigDecimal> map = new java.util.HashMap<>();
                    while (rs.next()) {
                        map.put(rs.getLong("material_id"), rs.getBigDecimal("price"));
                    }
                    return map;
                }, order.getId());
        assertEquals(0, new BigDecimal("2").compareTo(prices.get(MATERIAL_A)));
        assertEquals(0, new BigDecimal("3.20").compareTo(prices.get(MATERIAL_B)));
    }

    @Test
    @DisplayName("驳回后改单回草稿并清审核痕迹，重新提交可再审批")
    void rejectThenReopen() {
        PurchaseRequisition requisition = service.create(
                request(new BigDecimal("4"), new BigDecimal("1"), null, null));
        service.submit(requisition.getId());
        service.reject(requisition.getId());

        PurchaseRequisition rejected = service.detail(requisition.getId()).getRequisition();
        assertEquals("REJECTED", rejected.getStatus());

        service.update(requisition.getId(),
                request(new BigDecimal("6"), new BigDecimal("1"), null, null));
        PurchaseRequisition draft = service.detail(requisition.getId()).getRequisition();
        assertEquals("DRAFT", draft.getStatus());
        assertNull(draft.getAuditTime());
        assertEquals(0, new BigDecimal("6").compareTo(draft.getTotalAmount()));

        service.submit(requisition.getId());
        service.approve(requisition.getId());
        assertEquals("APPROVED", service.detail(requisition.getId()).getRequisition().getStatus());
    }

    @Test
    @DisplayName("非法操作：非草稿不能删、明细为空/数量为 0/物料重复都要拦")
    void invalidOperations() {
        PurchaseRequisition requisition = service.create(
                request(new BigDecimal("4"), new BigDecimal("1"), null, null));
        service.submit(requisition.getId());
        BusinessException delete = assertThrows(BusinessException.class,
                () -> service.delete(requisition.getId()));
        assertEquals(30002, delete.getCode());

        PurchaseRequisitionRequest empty = new PurchaseRequisitionRequest();
        empty.setItems(List.of());
        assertEquals(10001, assertThrows(BusinessException.class, () -> service.create(empty)).getCode());

        PurchaseRequisitionRequest zeroQty = request(new BigDecimal("0"), BigDecimal.ONE, null, null);
        assertEquals(10001, assertThrows(BusinessException.class, () -> service.create(zeroQty)).getCode());

        PurchaseRequisitionRequest duplicated = new PurchaseRequisitionRequest();
        duplicated.setItems(List.of(line(MATERIAL_A, BigDecimal.ONE, BigDecimal.ONE),
                line(MATERIAL_A, BigDecimal.TEN, BigDecimal.ONE)));
        assertEquals(10001, assertThrows(BusinessException.class, () -> service.create(duplicated)).getCode());

        PurchaseRequisitionRequest missing = new PurchaseRequisitionRequest();
        missing.setItems(List.of(line(880399L, BigDecimal.ONE, BigDecimal.ONE)));
        assertEquals(10001, assertThrows(BusinessException.class, () -> service.create(missing)).getCode());
    }

    @Test
    @DisplayName("开放平台推送：直接落 SUBMITTED + source_type=MES + 外部单号入库")
    void openApiPush() {
        RequisitionWriteRequest req = new RequisitionWriteRequest();
        req.setIdempotencyKey("MES-REQ-0001");
        req.setExternalNo("MES-BATCH-20261216");
        req.setRemark("MES 净需求 414");
        req.setLines(openApiLines(new BigDecimal("414"), new BigDecimal("3.2")));

        RequisitionWriteResponse response = openApiService.write(APP_KEY, req, "hash-0001");
        assertFalse(response.getIdempotent());
        assertTrue(response.getBizNo().startsWith("PR"));
        assertEquals("SUBMITTED", response.getStatus());
        assertEquals(1, response.getLineCount());
        assertEquals(0, new BigDecimal("1324.8").compareTo(response.getTotalAmount()));

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT id, status, source_type, external_no FROM pur_requisition WHERE doc_no = ?",
                response.getBizNo());
        assertEquals("SUBMITTED", row.get("status"));
        assertEquals("MES", row.get("source_type"));
        assertEquals("MES-BATCH-20261216", row.get("external_no"));
    }

    @Test
    @DisplayName("开放平台幂等：同键同内容回缓存不新建，同键异内容 40001")
    void openApiIdempotency() {
        RequisitionWriteRequest req = new RequisitionWriteRequest();
        req.setIdempotencyKey("MES-REQ-0002");
        req.setExternalNo("MES-BATCH-0002");
        req.setLines(openApiLines(new BigDecimal("10"), new BigDecimal("3")));

        RequisitionWriteResponse first = openApiService.write(APP_KEY, req, "hash-0002");
        RequisitionWriteResponse second = openApiService.write(APP_KEY, req, "hash-0002");
        assertTrue(second.getIdempotent());
        assertEquals(first.getBizNo(), second.getBizNo());

        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM pur_requisition WHERE external_no = 'MES-BATCH-0002'", Integer.class);
        assertEquals(1, count);

        BusinessException conflict = assertThrows(BusinessException.class,
                () -> openApiService.write(APP_KEY, req, "hash-different"));
        assertEquals(40001, conflict.getCode());

        RequisitionWriteRequest noKey = new RequisitionWriteRequest();
        noKey.setLines(openApiLines(BigDecimal.ONE, BigDecimal.ONE));
        assertEquals(10001, assertThrows(BusinessException.class,
                () -> openApiService.write(APP_KEY, noKey, "hash-x")).getCode());
    }

    @Test
    @DisplayName("M11-D 未提交的请购单可作废：关闭后不能再转单，重复关闭被拦")
    void closeSubmittedRequisition() {
        RequisitionWriteRequest req = new RequisitionWriteRequest();
        req.setIdempotencyKey("MES-REQ-CLOSE");
        req.setExternalNo("MES-BATCH-CLOSE");
        req.setLines(openApiLines(new BigDecimal("12"), new BigDecimal("3")));
        RequisitionWriteResponse response = openApiService.write(APP_KEY, req, "hash-close");

        Long id = jdbc.queryForObject("SELECT id FROM pur_requisition WHERE doc_no = ?",
                Long.class, response.getBizNo());
        service.close(id);
        assertEquals("CLOSED", jdbc.queryForObject(
                "SELECT status FROM pur_requisition WHERE id = ?", String.class, id));

        // 作废后不能再形成采购承诺
        BusinessException convert = assertThrows(BusinessException.class,
                () -> service.convert(id, SUPPLIER));
        assertEquals(30002, convert.getCode());
        // 重复作废要有明确提示，不能静默成功
        BusinessException again = assertThrows(BusinessException.class, () -> service.close(id));
        assertEquals(30002, again.getCode());
        assertTrue(again.getMessage().contains("已关闭"));
    }

    @Test
    @DisplayName("M11-D 驳回单可直接删除（明细一并删），草稿仍可删、已提交不可删")
    void deleteRejectedRequisition() {
        PurchaseRequisition rejected = service.create(
                request(new BigDecimal("4"), BigDecimal.ONE, null, null));
        service.submit(rejected.getId());
        service.reject(rejected.getId());
        service.delete(rejected.getId());
        // 删后按 id 查不到（10004 不存在）
        assertEquals(10004, assertThrows(BusinessException.class,
                () -> service.detail(rejected.getId())).getCode());

        Integer items = jdbc.queryForObject(
                "SELECT COUNT(*) FROM pur_requisition_item WHERE requisition_id = ? AND deleted = false",
                Integer.class, rejected.getId());
        assertEquals(0, items, "明细行必须一并删掉，不能留孤儿");

        // 草稿照常可删（回归验证没有收紧）
        PurchaseRequisition draft = service.create(
                request(new BigDecimal("4"), BigDecimal.ONE, null, null));
        service.delete(draft.getId());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM pur_requisition WHERE id = ? AND deleted = false",
                Integer.class, draft.getId()));
    }

    @Test
    @DisplayName("M12-A 进度查询：待审批 → 已转单带 PO 号，查无此单标 MISSING")
    void openApiProgress() {
        RequisitionWriteRequest req = new RequisitionWriteRequest();
        req.setIdempotencyKey("MES-REQ-PROG");
        req.setLines(openApiLines(new BigDecimal("12"), new BigDecimal("3")));
        String docNo = openApiService.write(APP_KEY, req, "hash-prog").getBizNo();

        List<RequisitionProgressView> before = queryService.requisitionProgress(
                List.of(docNo, "PR-UNKNOWN-0001"));
        assertEquals(2, before.size());
        RequisitionProgressView submitted = before.get(0);
        assertEquals("SUBMITTED", submitted.getStatus());
        assertEquals(0, new BigDecimal("12").compareTo(submitted.getRequestedQty()));
        assertEquals(0, BigDecimal.ZERO.compareTo(submitted.getReceivedQty()));
        assertNull(submitted.getOrderNo());
        assertFalse(submitted.getClosed());
        assertEquals("MISSING", before.get(1).getStatus(), "不存在的单号要能和「未转单」区分开");

        Long id = jdbc.queryForObject("SELECT id FROM pur_requisition WHERE doc_no = ?", Long.class, docNo);
        service.approve(id);
        PurchaseOrder order = service.convert(id, SUPPLIER);

        RequisitionProgressView converted = queryService.requisitionProgress(List.of(docNo)).get(0);
        assertEquals("CONVERTED", converted.getStatus());
        assertEquals(order.getDocNo(), converted.getOrderNo());
        assertEquals("DRAFT", converted.getOrderStatus());
        assertEquals(0, new BigDecimal("12").compareTo(converted.getRequestedQty()));
    }

    @Test
    @DisplayName("M12-A 入库进度按物料对齐：非本单物料的入库量不计入")
    void progressReceivedQtyByMaterial() {
        PurchaseRequisition requisition = service.create(
                request(new BigDecimal("12"), new BigDecimal("3"), new BigDecimal("5"), BigDecimal.ONE));
        service.submit(requisition.getId());
        service.approve(requisition.getId());
        PurchaseOrder order = service.convert(requisition.getId(), SUPPLIER);

        jdbc.update("UPDATE purchase_order_item SET received_qty = ? WHERE order_id = ? AND material_id = ?",
                new BigDecimal("10"), order.getId(), MATERIAL_A);
        jdbc.update("UPDATE purchase_order_item SET received_qty = ? WHERE order_id = ? AND material_id = ?",
                new BigDecimal("5"), order.getId(), MATERIAL_B);
        // 干扰行：不在 PR 里的物料入库 100，不能算进这张 PR 的进度
        jdbc.update("INSERT INTO purchase_order_item (id, tenant_id, order_id, material_id, quantity, received_qty) "
                + "VALUES (?, 1, ?, ?, ?, ?)", 880399L, order.getId(), 880399L,
                new BigDecimal("100"), new BigDecimal("100"));

        RequisitionProgressView view = queryService.requisitionProgress(
                List.of(requisition.getDocNo())).get(0);
        assertEquals(0, new BigDecimal("17").compareTo(view.getRequestedQty()));
        assertEquals(0, new BigDecimal("15").compareTo(view.getReceivedQty()));
    }

    @Test
    @DisplayName("M12-C 按默认供应商自动转单：两个供应商拆成两张采购订单")
    void convertAutoSplitsBySupplier() {
        jdbc.update("UPDATE base_material SET default_supplier_id = ? WHERE id = ?", SUPPLIER, MATERIAL_A);
        jdbc.update("UPDATE base_material SET default_supplier_id = ? WHERE id = ?", SUPPLIER_2, MATERIAL_B);

        PurchaseRequisition requisition = service.create(
                request(new BigDecimal("10"), new BigDecimal("2"), new BigDecimal("4"), new BigDecimal("5")));
        service.submit(requisition.getId());
        service.approve(requisition.getId());

        List<PurchaseOrder> orders = service.convertAuto(requisition.getId());
        assertEquals(2, orders.size(), "一张采购订单只能有一个供应商，必须拆单");
        assertEquals(SUPPLIER, orders.get(0).getSupplierId(), "分组保持请购行顺序");
        assertEquals(SUPPLIER_2, orders.get(1).getSupplierId());
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM purchase_order_item WHERE order_id = ?", Integer.class, orders.get(0).getId()));
        assertEquals(0, new BigDecimal("10").compareTo(jdbc.queryForObject(
                "SELECT quantity FROM purchase_order_item WHERE order_id = ?", BigDecimal.class, orders.get(0).getId())));

        Map<String, Object> pr = jdbc.queryForMap(
                "SELECT status, converted_order_id, converted_order_no, converted_order_nos "
                        + "FROM pur_requisition WHERE id = ?", requisition.getId());
        assertEquals("CONVERTED", pr.get("status"));
        assertEquals(orders.get(0).getId(), ((Number) pr.get("converted_order_id")).longValue());
        assertEquals(orders.get(0).getDocNo(), pr.get("converted_order_no"));
        assertEquals(orders.get(0).getDocNo() + "," + orders.get(1).getDocNo(), pr.get("converted_order_nos"));
    }

    @Test
    @DisplayName("M12-C 缺默认供应商：整体拒绝并点名物料，不静默少买")
    void convertAutoRequiresDefaultSupplier() {
        jdbc.update("UPDATE base_material SET default_supplier_id = ? WHERE id = ?", SUPPLIER, MATERIAL_A);
        PurchaseRequisition requisition = service.create(
                request(new BigDecimal("10"), new BigDecimal("2"), new BigDecimal("4"), new BigDecimal("5")));
        service.submit(requisition.getId());
        service.approve(requisition.getId());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.convertAuto(requisition.getId()));
        assertEquals(10001, ex.getCode());
        assertTrue(ex.getMessage().contains("REQ-MAT-B"), "报错要点名缺默认供应商的物料编码：" + ex.getMessage());

        assertEquals("APPROVED", jdbc.queryForObject(
                "SELECT status FROM pur_requisition WHERE id = ?", String.class, requisition.getId()));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM purchase_order WHERE remark LIKE CONCAT('%', ?, '%')", Integer.class,
                requisition.getDocNo()), "拒绝后不能留下半截采购订单");
    }

    @Test
    @DisplayName("M12-C 拆单后进度按全部关联采购订单聚合")
    void progressSumsSplitOrders() {
        jdbc.update("UPDATE base_material SET default_supplier_id = ? WHERE id = ?", SUPPLIER, MATERIAL_A);
        jdbc.update("UPDATE base_material SET default_supplier_id = ? WHERE id = ?", SUPPLIER_2, MATERIAL_B);
        PurchaseRequisition requisition = service.create(
                request(new BigDecimal("10"), new BigDecimal("2"), new BigDecimal("4"), new BigDecimal("5")));
        service.submit(requisition.getId());
        service.approve(requisition.getId());
        List<PurchaseOrder> orders = service.convertAuto(requisition.getId());

        jdbc.update("UPDATE purchase_order_item SET received_qty = ? WHERE order_id = ?",
                new BigDecimal("6"), orders.get(0).getId());
        jdbc.update("UPDATE purchase_order_item SET received_qty = ? WHERE order_id = ?",
                new BigDecimal("3"), orders.get(1).getId());

        RequisitionProgressView view = queryService.requisitionProgress(
                List.of(requisition.getDocNo())).get(0);
        assertEquals(0, new BigDecimal("14").compareTo(view.getRequestedQty()));
        assertEquals(0, new BigDecimal("9").compareTo(view.getReceivedQty()), "两张单的入库量都要算进来");
        assertTrue(view.getOrderNo().contains(orders.get(0).getDocNo()));
        assertTrue(view.getOrderNo().contains(orders.get(1).getDocNo()));
    }


    @Test
    @DisplayName("M12-F 部分转单：转 4/10 后仍可继续转，转满才 CONVERTED，单号串累加")
    void partialConvertKeepsApprovedUntilFull() {
        PurchaseRequisition requisition = service.create(
                request(new BigDecimal("10"), new BigDecimal("2"), null, null));
        service.submit(requisition.getId());
        service.approve(requisition.getId());
        Long lineId = service.detail(requisition.getId()).getItems().get(0).getId();

        PurchaseOrder first = service.convert(requisition.getId(), SUPPLIER, List.of(line(lineId, "4")));
        assertEquals(0, new BigDecimal("4").compareTo(jdbc.queryForObject(
                "SELECT quantity FROM purchase_order_item WHERE order_id = ?", BigDecimal.class, first.getId())));

        PurchaseRequisition afterFirst = service.detail(requisition.getId()).getRequisition();
        assertEquals("APPROVED", afterFirst.getStatus(), "还有剩余量，必须留在 APPROVED 才能再转");
        assertEquals(first.getDocNo(), afterFirst.getConvertedOrderNos());
        assertEquals(0, new BigDecimal("4").compareTo(service.detail(requisition.getId())
                .getItems().get(0).getConvertedQty()));

        PurchaseOrder second = service.convert(requisition.getId(), SUPPLIER, List.of(line(lineId, "6")));
        PurchaseRequisition done = service.detail(requisition.getId()).getRequisition();
        assertEquals("CONVERTED", done.getStatus());
        assertEquals(first.getDocNo() + "," + second.getDocNo(), done.getConvertedOrderNos(),
                "每次转单的单号都要追加，不能覆盖上一次");
        assertEquals(first.getDocNo(), done.getConvertedOrderNo(), "converted_order_no 仍记首张，兼容旧查询");
        assertEquals(0, new BigDecimal("10").compareTo(jdbc.queryForObject(
                "SELECT SUM(quantity) FROM purchase_order_item WHERE material_id = ? AND order_id IN (?,?)",
                BigDecimal.class, MATERIAL_A, first.getId(), second.getId())));
    }

    @Test
    @DisplayName("M12-F 超量与越权行：整单拒绝，已转量与订单都不动")
    void partialConvertRejectsOverQuantityAndForeignLine() {
        PurchaseRequisition requisition = service.create(
                request(new BigDecimal("10"), new BigDecimal("2"), null, null));
        service.submit(requisition.getId());
        service.approve(requisition.getId());
        Long lineId = service.detail(requisition.getId()).getItems().get(0).getId();

        service.convert(requisition.getId(), SUPPLIER, List.of(line(lineId, "6")));

        BusinessException over = assertThrows(BusinessException.class,
                () -> service.convert(requisition.getId(), SUPPLIER, List.of(line(lineId, "5"))));
        assertEquals(10001, over.getCode());
        assertTrue(over.getMessage().contains("剩余"), "报错要说清剩余多少：" + over.getMessage());

        BusinessException foreign = assertThrows(BusinessException.class,
                () -> service.convert(requisition.getId(), SUPPLIER,
                        List.of(line(lineId + 999_000L, "1"))));
        assertEquals(10001, foreign.getCode());
        assertTrue(foreign.getMessage().contains("不属于该请购单"), foreign.getMessage());

        assertEquals(0, new BigDecimal("6").compareTo(service.detail(requisition.getId())
                .getItems().get(0).getConvertedQty()), "被拒绝的转单不能改动已转量");
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM purchase_order WHERE remark LIKE CONCAT('%', ?, '%')", Integer.class,
                requisition.getDocNo()));
    }

    @Test
    @DisplayName("M12-F 全部转满后再转：被状态机拦住（CONVERTED 不再是 APPROVED）")
    void convertWithNoRemainingRejected() {
        PurchaseRequisition requisition = service.create(
                request(new BigDecimal("5"), new BigDecimal("2"), null, null));
        service.submit(requisition.getId());
        service.approve(requisition.getId());
        service.convert(requisition.getId(), SUPPLIER);

        // 转满即 CONVERTED，再转是状态不合法而不是「数量为 0」——状态机优先，避免用户以为还能继续转
        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.convertAuto(requisition.getId()));
        assertEquals(30002, ex.getCode());
        assertTrue(ex.getMessage().contains("CONVERTED"), ex.getMessage());
    }

    @Test
    @DisplayName("M12-F 自动转单也支持部分：两供应商各转一半，余额再转转满")
    void convertAutoPartially() {
        jdbc.update("UPDATE base_material SET default_supplier_id = ? WHERE id = ?", SUPPLIER, MATERIAL_A);
        jdbc.update("UPDATE base_material SET default_supplier_id = ? WHERE id = ?", SUPPLIER_2, MATERIAL_B);
        PurchaseRequisition requisition = service.create(
                request(new BigDecimal("10"), new BigDecimal("2"), new BigDecimal("4"), new BigDecimal("5")));
        service.submit(requisition.getId());
        service.approve(requisition.getId());
        List<PurchaseRequisitionItem> items = service.detail(requisition.getId()).getItems();

        List<PurchaseOrder> half = service.convertAuto(requisition.getId(),
                List.of(line(items.get(0).getId(), "3"), line(items.get(1).getId(), "2")));
        assertEquals(2, half.size());
        assertEquals("APPROVED", jdbc.queryForObject(
                "SELECT status FROM pur_requisition WHERE id = ?", String.class, requisition.getId()));

        List<PurchaseOrder> rest = service.convertAuto(requisition.getId());
        assertEquals(2, rest.size(), "余额按默认供应商仍是两张单");
        assertEquals("CONVERTED", jdbc.queryForObject(
                "SELECT status FROM pur_requisition WHERE id = ?", String.class, requisition.getId()));
        assertEquals(0, new BigDecimal("10").compareTo(jdbc.queryForObject(
                "SELECT SUM(quantity) FROM purchase_order_item WHERE material_id = ?", BigDecimal.class, MATERIAL_A)));
        assertEquals(0, new BigDecimal("4").compareTo(jdbc.queryForObject(
                "SELECT SUM(quantity) FROM purchase_order_item WHERE material_id = ?", BigDecimal.class, MATERIAL_B)));
    }

    @Test
    @DisplayName("M12-F 进度回查补已转量/剩余量：部分转单时剩余量 > 0")
    void progressReportsConvertedAndRemaining() {
        PurchaseRequisition requisition = service.create(
                request(new BigDecimal("10"), new BigDecimal("2"), null, null));
        service.submit(requisition.getId());
        service.approve(requisition.getId());
        Long lineId = service.detail(requisition.getId()).getItems().get(0).getId();
        service.convert(requisition.getId(), SUPPLIER, List.of(line(lineId, "4")));

        RequisitionProgressView view = queryService.requisitionProgress(
                List.of(requisition.getDocNo())).get(0);
        assertEquals(0, new BigDecimal("10").compareTo(view.getRequestedQty()));
        assertEquals(0, new BigDecimal("4").compareTo(view.getConvertedQty()));
        assertEquals(0, new BigDecimal("6").compareTo(view.getRemainingQty()));
    }

    private RequisitionConvertRequest.Line line(Long itemId, String quantity) {
        RequisitionConvertRequest.Line line = new RequisitionConvertRequest.Line();
        line.setItemId(itemId);
        line.setQuantity(new BigDecimal(quantity));
        return line;
    }

    private List<RequisitionWriteRequest.Line> openApiLines(BigDecimal qty, BigDecimal price) {
        RequisitionWriteRequest.Line line = new RequisitionWriteRequest.Line();
        line.setMaterialId(MATERIAL_A);
        line.setQuantity(qty);
        line.setPrice(price);
        return List.of(line);
    }

    @Test
    @DisplayName("M12-H 转单生成的采购订单记来源请购单，手工单来源为空，可按来源筛选")
    void orderRemembersSourceRequisition() {
        PurchaseRequisition requisition = service.create(
                request(new BigDecimal("10"), new BigDecimal("2"), null, null));
        service.submit(requisition.getId());
        service.approve(requisition.getId());
        Long lineId = service.detail(requisition.getId()).getItems().get(0).getId();

        String prNo = requisition.getDocNo();
        PurchaseOrder converted = service.convert(requisition.getId(), SUPPLIER, List.of(line(lineId, "4")));
        assertEquals(prNo, converted.getSourcePrNo(), "转单生成的订单必须带来源请购单号");
        assertEquals(requisition.getId(), converted.getSourcePrId());

        // 手工创建（走不带来源的重载）不编造来源
        PurchaseOrderRequest manualReq = new PurchaseOrderRequest();
        manualReq.setSupplierId(SUPPLIER);
        manualReq.setOrderDate(java.time.LocalDate.now());
        PurchaseOrderRequest.Item manualItem = new PurchaseOrderRequest.Item();
        manualItem.setMaterialId(MATERIAL_A);
        manualItem.setQuantity(new BigDecimal("1"));
        manualItem.setPrice(new BigDecimal("1"));
        manualReq.setItems(List.of(manualItem));
        PurchaseOrder manual = orderService.create(manualReq);
        assertNull(manual.getSourcePrNo(), "手工单没有来源就是空");

        // 按来源筛选：命中转单生成的单，手工单不出现
        List<Long> hits = orderService.page(1, 50, null, null, null, 7, prNo).getRecords()
                .stream().map(PurchaseOrder::getId).toList();
        assertTrue(hits.contains(converted.getId()), "按请购单号应能筛到转单生成的订单");
        assertFalse(hits.contains(manual.getId()), "手工单不应被来源筛选命中");

        // 拆单时每张订单都指回同一张请购单
        jdbc.update("UPDATE base_material SET default_supplier_id = ? WHERE id = ?", SUPPLIER, MATERIAL_A);
        PurchaseRequisition multi = service.create(
                request(new BigDecimal("3"), new BigDecimal("2"), null, null));
        service.submit(multi.getId());
        service.approve(multi.getId());
        List<PurchaseOrder> orders = service.convertAuto(multi.getId());
        assertFalse(orders.isEmpty());
        assertTrue(orders.stream().allMatch(o -> multi.getDocNo().equals(o.getSourcePrNo())),
                "按供应商拆出的每张订单都指向同一张请购单");
    }
}
