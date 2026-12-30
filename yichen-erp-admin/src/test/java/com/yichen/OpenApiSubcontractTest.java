package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.framework.config.TenantContext;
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
 * M118 委外工序：开放平台委外加工单建单与状态回查。
 *
 * <p>两道幂等都要单独测——只测幂等键会漏「MES 换键重推同一工序」，
 * 只测业务键会漏「网络重试同键不同体」被静默接受。</p>
 */
class OpenApiSubcontractTest extends PostgresIntegrationTest {

    private static final Long FINISHED = 883101L;
    private static final Long COMPONENT = 883102L;
    private static final Long SUPPLIER = 883103L;
    private static final Long WAREHOUSE = 883104L;
    private static final String APP_KEY = "ak_subcontract_test";
    private static final LocalDate DATE = LocalDate.of(2099, 3, 1);

    @Autowired private OpenApiSubcontractService service;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseSupplierMapper supplierMapper;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("DELETE FROM pur_subcontract_component WHERE subcontract_id IN "
                + "(SELECT id FROM pur_subcontract WHERE supplier_id = ?)", SUPPLIER);
        jdbc.update("DELETE FROM pur_subcontract_item WHERE subcontract_id IN "
                + "(SELECT id FROM pur_subcontract WHERE supplier_id = ?)", SUPPLIER);
        jdbc.update("DELETE FROM pur_subcontract WHERE supplier_id = ?", SUPPLIER);
        jdbc.update("DELETE FROM sys_open_idempotency WHERE app_key = ?", APP_KEY);

        material(FINISHED, "SC-E2E-FG", "委外成品");
        material(COMPONENT, "SC-E2E-CP", "委外组件");
        if (supplierMapper.selectById(SUPPLIER) == null) {
            BaseSupplier supplier = new BaseSupplier();
            supplier.setId(SUPPLIER);
            supplier.setCode("SC-E2E-SUP");
            supplier.setName("委外测试供应商");
            supplier.setStatus("ENABLED");
            supplier.setDeleted(false);
            supplierMapper.insert(supplier);
        }
        jdbc.update("INSERT INTO base_warehouse (id, tenant_id, code, name, status) "
                + "VALUES (?, 1, 'SC-E2E-WH', '委外测试仓', 'ENABLED') ON CONFLICT (id) DO NOTHING",
                WAREHOUSE);
    }

    // ------------------------------------------------------------------ 建单

    @Test
    @DisplayName("建单成功：状态 SUBMITTED、加工费合计 = 数量 × 单价、三列映射位落库")
    void createSubmitsAndTotals() {
        SubcontractWriteResponse res = service.write(APP_KEY, request("SC-E2E-1", "030", "idem-1"), "hash-1");

        assertNotNull(res.getBizNo());
        assertTrue(res.getBizNo().startsWith("SC"), "单号应是 SC 开头");
        // 建完即提交：没配审批规则时「提交即通过」变 APPROVED，配了规则停在 SUBMITTED；都算已提交
        assertTrue(List.of("SUBMITTED", "APPROVED").contains(res.getStatus()),
                "建单后必须已提交，不允许停在 DRAFT：" + res.getStatus());
        assertEquals(1, res.getLineCount());
        assertEquals(0, new BigDecimal("750").compareTo(res.getTotalProcessingAmount()),
                "60 × 12.5 = 750");
        assertFalse(res.getIdempotent());

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT external_no, source_type, source_ref FROM pur_subcontract WHERE doc_no = ?",
                res.getBizNo());
        assertEquals("SC-E2E-1", row.get("external_no"));
        assertEquals("MES_WO", row.get("source_type"));
        assertEquals("030", row.get("source_ref"));
    }

    @Test
    @DisplayName("成品只给编码不给 ID（MES 的物料 ID 与 ERP 不同源）：按编码兜底建成单，落库的是 ERP 的物料")
    void createResolvesMaterialByCode() {
        SubcontractWriteRequest req = request("SC-E2E-CODE", "031", "idem-code");
        // MES 侧真实的物料 ID 是它自己的雪花号，ERP 库里根本没有这颗物料
        req.getItems().get(0).setMaterialId(999_000_001L);
        req.getItems().get(0).setMaterialCode("SC-E2E-FG");
        req.getItems().get(0).getComponents().get(0).setMaterialId(999_000_002L);
        req.getItems().get(0).getComponents().get(0).setMaterialCode("SC-E2E-CP");

        SubcontractWriteResponse res = service.write(APP_KEY, req, "hash-code");

        assertNotNull(res.getBizNo());
        Map<String, Object> item = jdbc.queryForMap("SELECT material_id FROM pur_subcontract_item "
                + "WHERE subcontract_id = (SELECT id FROM pur_subcontract WHERE doc_no = ?)", res.getBizNo());
        assertEquals(FINISHED, ((Number) item.get("material_id")).longValue(),
                "成品必须解析成 ERP 自己的物料 ID，否则下游发料/收货全按错 ID 走");
        Map<String, Object> comp = jdbc.queryForMap("SELECT material_id FROM pur_subcontract_component "
                + "WHERE subcontract_id = (SELECT id FROM pur_subcontract WHERE doc_no = ?)", res.getBizNo());
        assertEquals(COMPONENT, ((Number) comp.get("material_id")).longValue());
    }

    @Test
    @DisplayName("成品既无有效 ID 也无编码：10001，报错点名成品与传过来的编码")
    void createWithoutAnyMaterialIdentityRejected() {
        SubcontractWriteRequest req = request("SC-E2E-NONE", "032", "idem-none");
        req.getItems().get(0).setMaterialId(999_000_009L);
        req.getItems().get(0).setMaterialCode("NO-SUCH-CODE");

        BusinessException e = assertThrows(BusinessException.class,
                () -> service.write(APP_KEY, req, "hash-none"));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("成品物料不存在"), e.getMessage());
        assertTrue(e.getMessage().contains("NO-SUCH-CODE"), "报错要带上传过来的编码，否则运维无从下手：" + e.getMessage());
        assertEquals(0, countByExternal("SC-E2E-NONE"), "解析失败不能落单");
    }

    @Test
    @DisplayName("同幂等键同内容重放：idempotent=true、单号不变、库里只有一张")
    void sameIdemKeyReplays() {
        SubcontractWriteResponse first = service.write(APP_KEY, request("SC-E2E-2", "030", "idem-2"), "hash-2");
        SubcontractWriteResponse again = service.write(APP_KEY, request("SC-E2E-2", "030", "idem-2"), "hash-2");

        assertTrue(again.getIdempotent());
        assertEquals(first.getBizNo(), again.getBizNo());
        assertEquals(1, countByExternal("SC-E2E-2"), "重放不该新建单据");
    }

    @Test
    @DisplayName("同幂等键不同内容：40001，不静默改单")
    void sameIdemKeyDifferentBodyConflicts() {
        service.write(APP_KEY, request("SC-E2E-3", "030", "idem-3"), "hash-3a");
        SubcontractWriteRequest changed = request("SC-E2E-3", "030", "idem-3");
        changed.getItems().get(0).setQuantity(new BigDecimal("99"));

        BusinessException e = assertThrows(BusinessException.class,
                () -> service.write(APP_KEY, changed, "hash-3b"));
        assertEquals(ErrorCode.IDEMPOTENCY_CONFLICT.getCode(), e.getCode());
        assertEquals(1, countByExternal("SC-E2E-3"));
    }

    @Test
    @DisplayName("业务键查重：换幂等键重推同一工单同一工序 → idempotent=true，不新建第二张")
    void sameBizKeyWithNewIdemKeyHitsExisting() {
        SubcontractWriteResponse first = service.write(APP_KEY, request("SC-E2E-4", "030", "idem-4a"), "hash-4a");
        SubcontractWriteResponse again = service.write(APP_KEY, request("SC-E2E-4", "030", "idem-4b"), "hash-4b");

        assertTrue(again.getIdempotent(), "同业务键必须命中既有单");
        assertEquals(first.getBizNo(), again.getBizNo());
        assertEquals(1, countByExternal("SC-E2E-4"));
    }

    @Test
    @DisplayName("同一工单不同工序：是两张单（业务键含工序序号）")
    void differentOperationMakesSecondOrder() {
        SubcontractWriteResponse op30 = service.write(APP_KEY, request("SC-E2E-5", "030", "idem-5a"), "hash-5a");
        SubcontractWriteResponse op50 = service.write(APP_KEY, request("SC-E2E-5", "050", "idem-5b"), "hash-5b");

        assertFalse(op50.getIdempotent());
        assertNotEquals(op30.getBizNo(), op50.getBizNo());
        assertEquals(2, countByExternal("SC-E2E-5"));
    }

    // ------------------------------------------------------------------ 校验

    @Test
    @DisplayName("供应商不存在：10001 且不建单")
    void supplierMissingRejected() {
        SubcontractWriteRequest req = request("SC-E2E-6", "030", "idem-6");
        req.setSupplierId(999999L);

        BusinessException e = assertThrows(BusinessException.class,
                () -> service.write(APP_KEY, req, "hash-6"));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertEquals(0, countByExternal("SC-E2E-6"));
    }

    @Test
    @DisplayName("数量为 0：10001")
    void zeroQuantityRejected() {
        SubcontractWriteRequest req = request("SC-E2E-7", "030", "idem-7");
        req.getItems().get(0).setQuantity(BigDecimal.ZERO);

        BusinessException e = assertThrows(BusinessException.class,
                () -> service.write(APP_KEY, req, "hash-7"));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertEquals(0, countByExternal("SC-E2E-7"));
    }

    @Test
    @DisplayName("同一成品物料重复两行：10001（提示同一物料），不建单")
    void duplicateMaterialRejected() {
        SubcontractWriteRequest req = request("SC-E2E-8", "030", "idem-8");
        SubcontractWriteRequest.Item copy = new SubcontractWriteRequest.Item();
        copy.setMaterialId(FINISHED);
        copy.setQuantity(new BigDecimal("10"));
        copy.setUnitPrice(new BigDecimal("1"));
        req.getItems().add(copy);

        BusinessException e = assertThrows(BusinessException.class,
                () -> service.write(APP_KEY, req, "hash-8"));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("同一成品物料"), "文案要点明重复物料：" + e.getMessage());
        assertEquals(0, countByExternal("SC-E2E-8"));
    }

    @Test
    @DisplayName("组件单位用量 ≤ 0：10001")
    void componentQtyPerUnitRejected() {
        SubcontractWriteRequest req = request("SC-E2E-9", "030", "idem-9");
        req.getItems().get(0).getComponents().get(0).setQtyPerUnit(BigDecimal.ZERO);

        BusinessException e = assertThrows(BusinessException.class,
                () -> service.write(APP_KEY, req, "hash-9"));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertEquals(0, countByExternal("SC-E2E-9"));
    }

    @Test
    @DisplayName("缺外部单号 / 缺工序序号 / 来源类型非 MES_WO：一律 10001")
    void mappingFieldsRequired() {
        SubcontractWriteRequest noExternal = request("SC-E2E-10", "030", "idem-10a");
        noExternal.setExternalNo(null);
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), assertThrows(BusinessException.class,
                () -> service.write(APP_KEY, noExternal, "hash-10a")).getCode());

        SubcontractWriteRequest noRef = request("SC-E2E-10", "030", "idem-10b");
        noRef.setSourceRef(" ");
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), assertThrows(BusinessException.class,
                () -> service.write(APP_KEY, noRef, "hash-10b")).getCode());

        SubcontractWriteRequest badType = request("SC-E2E-10", "030", "idem-10c");
        badType.setSourceType("MANUAL");
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), assertThrows(BusinessException.class,
                () -> service.write(APP_KEY, badType, "hash-10c")).getCode());

        assertEquals(0, countByExternal("SC-E2E-10"));
    }

    // ------------------------------------------------------------------ 状态回查

    @Test
    @DisplayName("状态回查：按外部单号返回头 + 行，receivedQty=0；未知单号只省略不报错")
    void statusQueryReturnsHeaderAndLines() {
        SubcontractWriteResponse created = service.write(APP_KEY, request("SC-E2E-11", "030", "idem-11"), "hash-11");

        List<SubcontractStatusView> views = service.status(List.of("SC-E2E-11", "SC-NOT-EXIST"));
        assertEquals(1, views.size(), "未知外部单号应被省略");
        SubcontractStatusView view = views.get(0);
        assertEquals(created.getBizNo(), view.getBizNo());
        assertEquals("030", view.getSourceRef());
        assertTrue(List.of("SUBMITTED", "APPROVED").contains(view.getStatus()),
                "回查状态应与建单一致：" + view.getStatus());
        assertEquals(1, view.getItems().size());
        assertEquals(0, BigDecimal.ZERO.compareTo(view.getItems().get(0).getReceivedQty()),
                "未收货时已收量为 0");
        assertEquals(1, view.getItems().get(0).getComponentCount());
    }

    @Test
    @DisplayName("状态回查空列表 / 超过 20 个：10001")
    void statusQueryGuards() {
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), assertThrows(BusinessException.class,
                () -> service.status(List.of())).getCode());

        List<String> tooMany = new ArrayList<>();
        for (int i = 0; i < 21; i++) {
            tooMany.add("SC-MANY-" + i);
        }
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), assertThrows(BusinessException.class,
                () -> service.status(tooMany)).getCode());
    }

    // ------------------------------------------------------------------ 夹具

    private SubcontractWriteRequest request(String externalNo, String sourceRef, String idemKey) {
        SubcontractWriteRequest req = new SubcontractWriteRequest();
        req.setIdempotencyKey(idemKey);
        req.setExternalNo(externalNo);
        req.setSourceRef(sourceRef);
        req.setSupplierId(SUPPLIER);
        req.setWarehouseId(WAREHOUSE);
        req.setSubcontractDate(DATE);
        req.setRemark("MES 委外工序 " + sourceRef);

        SubcontractWriteRequest.Component component = new SubcontractWriteRequest.Component();
        component.setMaterialId(COMPONENT);
        component.setQtyPerUnit(new BigDecimal("1"));

        SubcontractWriteRequest.Item item = new SubcontractWriteRequest.Item();
        item.setMaterialId(FINISHED);
        item.setQuantity(new BigDecimal("60"));
        item.setUnitPrice(new BigDecimal("12.5"));
        item.setComponents(new ArrayList<>(List.of(component)));

        req.setItems(new ArrayList<>(List.of(item)));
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
        material.setPurchasePrice(new BigDecimal("3.00"));
        material.setStatus("ENABLED");
        material.setDeleted(false);
        materialMapper.insert(material);
    }

    private int countByExternal(String externalNo) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM pur_subcontract WHERE external_no = ?", Integer.class, externalNo);
        return count == null ? 0 : count;
    }
}
