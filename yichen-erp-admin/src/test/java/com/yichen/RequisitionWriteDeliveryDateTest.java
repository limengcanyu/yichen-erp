package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.framework.config.TenantContext;
import com.yichen.openapi.dto.RequisitionWriteRequest;
import com.yichen.openapi.service.OpenApiRequisitionService;
import com.yichen.purchase.dto.PurchaseRequisitionRequest;
import com.yichen.common.BusinessException;
import com.yichen.purchase.entity.PurchaseOrder;
import com.yichen.purchase.entity.PurchaseRequisition;
import com.yichen.purchase.service.PurchaseRequisitionService;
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
 * M24-F 请购单行「需求到货日」：两个写入入口（手工建单 / MES 推送）都要落库，
 * 转采购订单时要继承到 PO 行。
 *
 * <p>为什么两个入口都测：漏一个的表现是「页面能填、MES 推不进来」或反之，
 * 两边都通但字段静默丢失，MRP 在途永远算成「无日期」——这是 Jackson 丢字段的典型坑。
 */
class RequisitionWriteDeliveryDateTest extends PostgresIntegrationTest {

    private static final Long MATERIAL_A = 882401L;
    private static final Long SUPPLIER = 882402L;
    private static final String APP_KEY = "ak_requisition_date_test";
    private static final LocalDate DUE = LocalDate.of(2099, 2, 15);

    @Autowired private PurchaseRequisitionService service;
    @Autowired private OpenApiRequisitionService openApiService;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseSupplierMapper supplierMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("DELETE FROM pur_requisition_item WHERE material_id = ?", MATERIAL_A);
        jdbc.update("DELETE FROM pur_requisition WHERE doc_no LIKE 'PR%'");
        jdbc.update("DELETE FROM purchase_order_item WHERE material_id = ?", MATERIAL_A);
        jdbc.update("DELETE FROM purchase_order WHERE supplier_id = ?", SUPPLIER);
        jdbc.update("DELETE FROM sys_open_idempotency WHERE app_key = ?", APP_KEY);
        jdbc.update("UPDATE base_material SET default_supplier_id = ? WHERE id = ?", SUPPLIER, MATERIAL_A);

        if (materialMapper.selectById(MATERIAL_A) == null) {
            BaseMaterial material = new BaseMaterial();
            material.setId(MATERIAL_A);
            material.setCode("REQ-DATE-MAT");
            material.setName("请购交期测试物料");
            material.setUnit("PCS");
            material.setPurchasePrice(new BigDecimal("5.00"));
            material.setDefaultSupplierId(SUPPLIER);
            material.setStatus("ENABLED");
            material.setDeleted(false);
            materialMapper.insert(material);
        }
        if (supplierMapper.selectById(SUPPLIER) == null) {
            BaseSupplier supplier = new BaseSupplier();
            supplier.setId(SUPPLIER);
            supplier.setCode("REQ-DATE-SUP");
            supplier.setName("请购交期测试供应商");
            supplier.setStatus("ENABLED");
            supplier.setDeleted(false);
            supplierMapper.insert(supplier);
        }
    }

    @Test
    @DisplayName("手工建单带需求到货日落库并以明细回显")
    void manualCreatePersistsDeliveryDate() {
        PurchaseRequisition requisition = service.create(
                manualRequest(new BigDecimal("10"), DUE));

        assertEquals(DUE, rowDeliveryDate(requisition.getId()), "明细行应带需求到货日");
    }

    @Test
    @DisplayName("不传交期落空值，不默认「今天 + 提前期」（未指定是业务事实，不能伪造）")
    void absentDateStaysNull() {
        PurchaseRequisition requisition = service.create(
                manualRequest(new BigDecimal("5"), null));

        assertNull(rowDeliveryDate(requisition.getId()), "不传就该是空");
    }

    @Test
    @DisplayName("编辑整单覆盖：清空交期能真正置 null（不靠 updateById 的 null 跳过）")
    void updateCanClearDeliveryDate() {
        PurchaseRequisition requisition = service.create(
                manualRequest(new BigDecimal("8"), DUE));
        assertEquals(DUE, rowDeliveryDate(requisition.getId()));

        // 整单覆盖：行被删除重插，所以清空必然是 null，不会被 updateById 静默留下旧值
        service.update(requisition.getId(), manualRequest(new BigDecimal("8"), null));

        assertNull(rowDeliveryDate(requisition.getId()), "清空后必须是 null");
    }

    @Test
    @DisplayName("同物料不同到货日允许多行（MES 按需求日拆行推单的常态）")
    void sameMaterialWithDifferentDatesIsAllowed() {
        PurchaseRequisitionRequest req = new PurchaseRequisitionRequest();
        req.setItems(List.of(
                item(new BigDecimal("30"), DUE),
                item(new BigDecimal("70"), DUE.plusDays(4))));

        PurchaseRequisition requisition = service.create(req);

        List<LocalDate> dates = jdbc.queryForList(
                "SELECT delivery_date FROM pur_requisition_item WHERE requisition_id = ? "
                        + "AND deleted = FALSE ORDER BY line_no", LocalDate.class, requisition.getId());
        assertEquals(List.of(DUE, DUE.plusDays(4)), dates, "两行各自带自己的到货日");
    }

    @Test
    @DisplayName("同物料同一到货日仍然拒绝（合并没有信息量的重复行）")
    void sameMaterialSameDateIsRejected() {
        PurchaseRequisitionRequest req = new PurchaseRequisitionRequest();
        req.setItems(List.of(
                item(new BigDecimal("30"), DUE),
                item(new BigDecimal("70"), DUE)));

        BusinessException ex = assertThrows(BusinessException.class, () -> service.create(req));
        assertTrue(ex.getMessage().contains("同一物料同一需求到货日"), ex.getMessage());
    }

    @Test
    @DisplayName("MES 推送带交期落库；转采购订单时继承到 PO 行")
    void openApiPushAndConvertInheritsDate() {
        RequisitionWriteRequest req = new RequisitionWriteRequest();
        req.setIdempotencyKey("MES-REQ-DATE-0001");
        req.setExternalNo("MES-BATCH-DATE");
        req.setRequestDate(LocalDate.now());
        RequisitionWriteRequest.Line line = new RequisitionWriteRequest.Line();
        line.setMaterialId(MATERIAL_A);
        line.setQuantity(new BigDecimal("414"));
        line.setPrice(new BigDecimal("3.2"));
        line.setDeliveryDate(DUE);
        req.setLines(List.of(line));

        String docNo = openApiService.write(APP_KEY, req, "hash-date-0001").getBizNo();
        Long requisitionId = jdbc.queryForObject(
                "SELECT id FROM pur_requisition WHERE doc_no = ?", Long.class, docNo);
        assertEquals(DUE, rowDeliveryDate(requisitionId), "推送行交期落库");

        // 开放平台推送建出的单直接是 SUBMITTED，审批后才能转单
        service.approve(requisitionId);
        PurchaseOrder order = service.convert(requisitionId, SUPPLIER);

        Map<String, Object> poItem = jdbc.queryForMap(
                "SELECT delivery_date FROM purchase_order_item WHERE order_id = ?", order.getId());
        assertEquals(DUE, ((java.sql.Date) poItem.get("delivery_date")).toLocalDate(),
                "PR 交期应继承到 PO 行（PO 侧 resolveDeliveryDate 显式优先）");
    }

    private LocalDate rowDeliveryDate(Long requisitionId) {
        List<LocalDate> dates = jdbc.queryForList(
                "SELECT delivery_date FROM pur_requisition_item WHERE requisition_id = ? "
                        + "AND deleted = FALSE ORDER BY line_no",
                LocalDate.class, requisitionId);
        assertFalse(dates.isEmpty(), "明细行不该为空");
        return dates.get(0);
    }

    private PurchaseRequisitionRequest.Item item(BigDecimal qty, LocalDate deliveryDate) {
        PurchaseRequisitionRequest.Item item = new PurchaseRequisitionRequest.Item();
        item.setMaterialId(MATERIAL_A);
        item.setQuantity(qty);
        item.setPrice(new BigDecimal("5.00"));
        item.setDeliveryDate(deliveryDate);
        return item;
    }

    private PurchaseRequisitionRequest manualRequest(BigDecimal qty, LocalDate deliveryDate) {
        PurchaseRequisitionRequest req = new PurchaseRequisitionRequest();
        req.setRemark("交期测试");
        PurchaseRequisitionRequest.Item item = new PurchaseRequisitionRequest.Item();
        item.setMaterialId(MATERIAL_A);
        item.setQuantity(qty);
        item.setPrice(new BigDecimal("5.00"));
        item.setDeliveryDate(deliveryDate);
        List<PurchaseRequisitionRequest.Item> items = new ArrayList<>();
        items.add(item);
        req.setItems(items);
        return req;
    }
}
