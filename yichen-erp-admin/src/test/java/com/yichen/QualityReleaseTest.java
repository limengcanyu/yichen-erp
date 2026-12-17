package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.entity.InvStock;
import com.yichen.inventory.service.InventoryService;
import com.yichen.openapi.dto.QualityReleaseRequest;
import com.yichen.openapi.dto.QualityReleaseResponse;
import com.yichen.openapi.dto.StockWriteRequest;
import com.yichen.openapi.service.OpenApiQualityReleaseService;
import com.yichen.openapi.service.OpenApiWriteService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 质检判定自动放行（M15）：MES 判定确认回写 ERP 后，ERP 按自家台账自动搬库存状态。
 *
 * <p>覆盖设计文档第 9 章的 7 个用例：复检放行、未检后判不合格、已在目标状态跳过、
 * 无入库流水跳过、幂等（含跳过缓存）、冻结后复检、非法判定与空余量。
 */
class QualityReleaseTest extends PostgresIntegrationTest {

    private static final Long MATERIAL = 880601L;
    private static final Long WAREHOUSE = 880602L;
    private static final String APP_KEY = "ak_quality_release_test";
    private static final String WORK_ORDER = "WO202612178801";
    private static final String INSPECTION = "FQC202612178801";
    private static final String HASH = "hash-release";

    @Autowired private OpenApiWriteService writeService;
    @Autowired private OpenApiQualityReleaseService releaseService;
    @Autowired private InventoryService inventoryService;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        if (materialMapper.selectById(MATERIAL) == null) {
            BaseMaterial material = new BaseMaterial();
            material.setId(MATERIAL);
            material.setCode("OA-QR-MAT");
            material.setName("质量放行测试物料");
            material.setUnit("PCS");
            material.setStatus("ENABLED");
            material.setDeleted(false);
            materialMapper.insert(material);
        }
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse warehouse = new BaseWarehouse();
            warehouse.setId(WAREHOUSE);
            warehouse.setCode("OA-QR-WH");
            warehouse.setName("质量放行测试仓");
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
    @DisplayName("不合格入库后复检合格：质检库存自动放行到非限制，转移单系统审核")
    void releaseQcAfterRecheck() {
        inbound("IN-1", "10", "UNQUALIFIED");
        assertQty("0", "10", "0");

        QualityReleaseResponse resp = release("UD-1", "PASS");

        assertFalse(resp.isSkipped());
        assertEquals(InventoryService.STATUS_QC, resp.getFromStatus());
        assertEquals(InventoryService.STATUS_UNRESTRICTED, resp.getToStatus());
        assertEquals(0, new BigDecimal("10").compareTo(resp.getQuantity()));
        assertEquals(0, new BigDecimal("10").compareTo(resp.getBalanceQty()));
        assertTrue(resp.getBizNo().startsWith("ST"), "应生成 ST 开头的转移单，实际：" + resp.getBizNo());
        assertQty("10", "0", "0");

        // 转移单：已审核、审核人为空（系统自动）、审核时间有值、备注带检验单号
        Map<String, Object> doc = jdbc.queryForMap(
                "SELECT status, auditor_id, audit_time, remark, from_status, to_status "
                        + "FROM inv_status_transfer ORDER BY id DESC LIMIT 1");
        assertEquals("APPROVED", doc.get("status"));
        assertNull(doc.get("auditor_id"), "自动放行不应伪造审核人");
        assertNotNull(doc.get("audit_time"));
        assertTrue(String.valueOf(doc.get("remark")).contains(INSPECTION),
                "备注应带检验单号，实际：" + doc.get("remark"));
        assertEquals("QC", doc.get("from_status"));
        assertEquals("UNRESTRICTED", doc.get("to_status"));

        // 两条镜像流水：源状态出、目标状态入
        Integer flows = jdbc.queryForObject(
                "SELECT COUNT(*) FROM inv_transaction WHERE material_id = ? AND trans_type = 'QC_TO_UN'",
                Integer.class, MATERIAL);
        assertEquals(2, flows);
        BigDecimal sum = jdbc.queryForObject(
                "SELECT COALESCE(SUM(quantity), 0) FROM inv_transaction WHERE material_id = ? AND trans_type = 'QC_TO_UN'",
                BigDecimal.class, MATERIAL);
        assertEquals(0, BigDecimal.ZERO.compareTo(sum), "一负一正应相互抵消");
    }

    @Test
    @DisplayName("完工未检后判不合格：非限制库存自动冻结")
    void failAfterUninspected() {
        inbound("IN-2", "8", "UNINSPECTED");
        assertQty("8", "0", "0");

        QualityReleaseResponse resp = release("UD-2", "FAIL");

        assertFalse(resp.isSkipped());
        assertEquals(InventoryService.STATUS_UNRESTRICTED, resp.getFromStatus());
        assertEquals(InventoryService.STATUS_BLOCKED, resp.getToStatus());
        assertQty("0", "0", "8");
        Integer flows = jdbc.queryForObject(
                "SELECT COUNT(*) FROM inv_transaction WHERE material_id = ? AND trans_type = 'UN_TO_BLOCK'",
                Integer.class, MATERIAL);
        assertEquals(2, flows);
    }

    @Test
    @DisplayName("已在目标状态：返回 skipped 而不是报错，且不产生转移单")
    void alreadyAtTargetSkipped() {
        inbound("IN-3", "6", "QUALIFIED");

        QualityReleaseResponse resp = release("UD-3", "PASS");

        assertTrue(resp.isSkipped());
        assertEquals(0, BigDecimal.ZERO.compareTo(resp.getQuantity()));
        assertNull(resp.getBizNo());
        assertTrue(resp.getReason().contains("无需重复放行"), "实际：" + resp.getReason());
        assertQty("6", "0", "0");
        Integer docs = jdbc.queryForObject("SELECT COUNT(*) FROM inv_status_transfer", Integer.class);
        assertEquals(0, docs, "跳过时不应产生转移单");
    }

    @Test
    @DisplayName("查不到工单入库流水：返回 skipped 并说明原因")
    void missingInboundSkipped() {
        QualityReleaseRequest req = request("UD-4", "PASS");
        req.setExternalNo("WO-NOT-EXIST");

        QualityReleaseResponse resp = releaseService.release(APP_KEY, req, HASH);

        assertTrue(resp.isSkipped());
        assertTrue(resp.getReason().contains("未找到"), "实际：" + resp.getReason());
        Integer docs = jdbc.queryForObject("SELECT COUNT(*) FROM inv_status_transfer", Integer.class);
        assertEquals(0, docs);
    }

    @Test
    @DisplayName("幂等：同键重放回缓存、改内容报 40001、跳过结果同样进缓存")
    void idempotent() {
        inbound("IN-5", "10", "UNQUALIFIED");
        QualityReleaseResponse first = release("UD-5", "PASS");
        assertFalse(first.isIdempotent());

        QualityReleaseResponse replay = release("UD-5", "PASS");
        assertTrue(replay.isIdempotent());
        assertEquals(first.getBizNo(), replay.getBizNo());
        Integer docs = jdbc.queryForObject("SELECT COUNT(*) FROM inv_status_transfer", Integer.class);
        assertEquals(1, docs, "重放不能重复建单");
        assertQty("10", "0", "0");

        // 同键换内容：即使业务上已无库存可转，也必须先被幂等校验拦住
        BusinessException conflict = assertThrows(BusinessException.class,
                () -> release("UD-5", "FAIL"));
        assertEquals(40001, conflict.getCode());

        // 跳过结果也缓存：同键重投仍是 skipped + idempotent
        QualityReleaseResponse skippedFirst = release("UD-5-B", "PASS");
        assertTrue(skippedFirst.isSkipped());
        QualityReleaseResponse skippedReplay = release("UD-5-B", "PASS");
        assertTrue(skippedReplay.isSkipped());
        assertTrue(skippedReplay.isIdempotent());
    }

    @Test
    @DisplayName("冻结后复检合格：冻结库存解冻回非限制")
    void releaseBlockedAfterRecheck() {
        inbound("IN-6", "10", "UNINSPECTED");
        release("UD-6A", "FAIL");
        assertQty("0", "0", "10");

        QualityReleaseResponse resp = release("UD-6B", "PASS");

        assertFalse(resp.isSkipped());
        assertEquals(InventoryService.STATUS_BLOCKED, resp.getFromStatus());
        assertEquals(InventoryService.STATUS_UNRESTRICTED, resp.getToStatus());
        assertQty("10", "0", "0");
    }

    @Test
    @DisplayName("非法判定报 10001；源状态余量被转空后返回 skipped 而不是库存不足")
    void illegalDecisionAndEmptySource() {
        inbound("IN-7", "5", "UNQUALIFIED");

        QualityReleaseRequest bad = request("UD-7", "MAYBE");
        BusinessException e = assertThrows(BusinessException.class,
                () -> releaseService.release(APP_KEY, bad, HASH));
        assertEquals(10001, e.getCode());

        // 先把质检库存手工转走（模拟仓库自己先处理了），再从 MES 角度放行
        jdbc.update("UPDATE inv_stock SET quantity = 5, qc_qty = 0 WHERE material_id = ? AND warehouse_id = ?",
                MATERIAL, WAREHOUSE);
        QualityReleaseResponse resp = release("UD-7-B", "PASS");
        assertTrue(resp.isSkipped(), "无可转量应是跳过，不是 30001");
    }

    // ---------------------------------------------------------------- 辅助

    private void inbound(String idemKey, String qty, String qualityStatus) {
        StockWriteRequest request = new StockWriteRequest();
        request.setIdempotencyKey(idemKey);
        request.setMaterialId(MATERIAL);
        request.setWarehouseId(WAREHOUSE);
        request.setQuantity(new BigDecimal(qty));
        request.setPrice(new BigDecimal("3"));
        request.setExternalNo(WORK_ORDER);
        request.setQualityStatus(qualityStatus);
        request.setInspectionNo(INSPECTION);
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND, request, "hash-in-" + idemKey);
    }

    private QualityReleaseRequest request(String idemKey, String decision) {
        QualityReleaseRequest request = new QualityReleaseRequest();
        request.setIdempotencyKey(idemKey);
        request.setExternalNo(WORK_ORDER);
        request.setInspectionNo(INSPECTION);
        request.setDecision(decision);
        return request;
    }

    /**
     * 请求指纹按「幂等键 + 判定」拼（真实链路由签名过滤器对 body 求 SHA256）：
     * 同键同内容才能命中缓存，同键改判定必须撞 40001。
     */
    private QualityReleaseResponse release(String idemKey, String decision) {
        return releaseService.release(APP_KEY, request(idemKey, decision),
                HASH + "-" + idemKey + "-" + decision);
    }

    private void assertQty(String unrestricted, String qc, String blocked) {
        InvStock stock = inventoryService.getStock(MATERIAL, WAREHOUSE);
        assertNotNull(stock, "库存台账应存在");
        assertEquals(0, new BigDecimal(unrestricted).compareTo(nz(stock.getQuantity())),
                "非限制数量不符，实际：" + stock.getQuantity());
        assertEquals(0, new BigDecimal(qc).compareTo(nz(stock.getQcQty())),
                "质检数量不符，实际：" + stock.getQcQty());
        assertEquals(0, new BigDecimal(blocked).compareTo(nz(stock.getBlockedQty())),
                "冻结数量不符，实际：" + stock.getBlockedQty());
    }

    private static BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}
