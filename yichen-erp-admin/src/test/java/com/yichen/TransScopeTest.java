package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.service.InventoryService;
import com.yichen.report.dto.TransScopeResponse;
import com.yichen.report.dto.TransScopeRow;
import com.yichen.report.dto.ValuationResponse;
import com.yichen.report.service.InventoryCostService;
import com.yichen.report.service.TransScopeService;
import com.yichen.report.support.TransTypeScope;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M56 库存流水记账口径三分 + 记账范围自检。
 *
 * <p>口径（见 {@code docs/inventory-booked-scope-design.md}）：
 * 本期业务金额 = 已记账（{@code BOOKED}）+ 不记账（{@code NEUTRAL}，调拨/状态转移，成对 ±、净额 0）
 * + 应记未记（{@code UNBOOKED}，含未登记的新类型）。三桶互斥，且都由 SQL 各自聚合，不互相倒挤。
 */
class TransScopeTest extends PostgresIntegrationTest {

    private static final Long MATERIAL = 880601L;
    private static final Long WH1 = 880602L;
    private static final Long WH2 = 880603L;
    private static final Long MAT_OPENING = 880604L;
    private static final LocalDate TODAY = LocalDate.now();

    @Autowired private InventoryService inventoryService;
    @Autowired private InventoryCostService inventoryCostService;
    @Autowired private TransScopeService transScopeService;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("DELETE FROM inv_transaction WHERE material_id IN (?, ?)", MATERIAL, MAT_OPENING);
        jdbc.update("DELETE FROM inv_stock WHERE material_id IN (?, ?)", MATERIAL, MAT_OPENING);
        jdbc.update("DELETE FROM inv_stock_daily WHERE material_id IN (?, ?)", MATERIAL, MAT_OPENING);
        material(MATERIAL, "TS-TEST-MAT", "口径自检测试物料");
        material(MAT_OPENING, "TS-TEST-OPEN", "期初口径测试物料");
        warehouse(WH1, "TS-WH-1", "口径测试一号仓");
        warehouse(WH2, "TS-WH-2", "口径测试二号仓");
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- 分类单一出处

    @Test
    @DisplayName("分类：采购入库=已记账、调拨/状态转移=不记账、只进损益单列、没登记过=应记未记（不是中性）")
    void scopeGrouping() {
        assertEquals(TransTypeScope.BOOKED, TransTypeScope.scopeOf("PUR_IN"));
        assertEquals(TransTypeScope.BOOKED, TransTypeScope.scopeOf("COST_ADJ"));
        assertEquals(TransTypeScope.NEUTRAL, TransTypeScope.scopeOf("TRANSFER_OUT"));
        assertEquals(TransTypeScope.NEUTRAL, TransTypeScope.scopeOf("UN_TO_QC"));
        // M89 第四桶：只出 FI 凭证、不动存货
        assertEquals(TransTypeScope.FIN_ONLY, TransTypeScope.scopeOf("COST_REALIZED"));
        assertTrue(TransTypeScope.registered("COST_REALIZED"));
        assertFalse(TransTypeScope.affectsStock("COST_REALIZED"), "只进损益的类型不能影响结存");
        assertTrue(TransTypeScope.affectsStock("COST_ADJ"));
        // 关键：未登记绝不默认中性——默认中性会把真漏账静默藏起来
        assertEquals(TransTypeScope.UNBOOKED, TransTypeScope.scopeOf("FOO_BAR"));
        assertEquals(TransTypeScope.UNBOOKED, TransTypeScope.scopeOf(null));
        assertFalse(TransTypeScope.registered("FOO_BAR"));
        assertTrue(TransTypeScope.registered("TRANSFER_IN"));
    }

    @Test
    @DisplayName("所有已登记类型都有中文名，明细账不会露出原始码（坑 39）")
    void everyRegisteredTypeHasLabel() {
        for (String type : TransTypeScope.BOOKED_TYPES) {
            assertNotNull(TransTypeScope.labelOf(type), "已记账类型缺中文名：" + type);
        }
        for (String type : TransTypeScope.NEUTRAL_TYPES) {
            assertNotNull(TransTypeScope.labelOf(type), "不记账类型缺中文名：" + type);
        }
        // M89：新增第四桶后必须一起遍历，否则新类型漏登记中文名只会让某个页面显示原码
        for (String type : TransTypeScope.FIN_ONLY_TYPES) {
            assertNotNull(TransTypeScope.labelOf(type), "只进损益类型缺中文名：" + type);
        }
        assertEquals("非限制转质检", TransTypeScope.labelOf("UN_TO_QC"));
        assertEquals("成本重估", TransTypeScope.labelOf("COST_ADJ"));
        assertEquals("成本差异结转", TransTypeScope.labelOf("COST_REALIZED"));
    }

    // ---------------------------------------------------------------- 三分口径

    @Test
    @DisplayName("只有采购入库：全部落在已记账，其余两桶为 0")
    void bookedOnly() {
        purchaseIn("10", "10");

        TransScopeResponse resp = transScope(null, null, null);
        assertAmount("100", resp.getBookedAmount());
        assertAmount("0", resp.getNeutralAmount());
        assertAmount("0", resp.getUnbookedAmount());
        assertTrue(resp.getUnknownTypes().isEmpty(), "没有未登记类型");
        assertAmount("0", resp.getNeutralNetCheck());
    }

    @Test
    @DisplayName("调拨一对腿：算「不记账」而不是「应记未记」，全仓净额恒 0")
    void transferPairIsNeutral() {
        purchaseIn("10", "10");
        transferOut("4");
        transferIn("4", "10");

        TransScopeResponse resp = transScope(null, null, null);
        assertAmount("100", resp.getBookedAmount());
        assertAmount("0", resp.getNeutralAmount(), "调拨一对 ±40 相抵");
        assertAmount("0", resp.getUnbookedAmount(), "调拨不该被报成漏账");
        assertEquals(TransTypeScope.NEUTRAL, rowOf(resp, "TRANSFER_OUT").getScope());
        assertEquals(TransTypeScope.NEUTRAL, rowOf(resp, "TRANSFER_IN").getScope());
        assertAmount("-40", rowOf(resp, "TRANSFER_OUT").getAmount());
        assertAmount("40", rowOf(resp, "TRANSFER_IN").getAmount());
    }

    @Test
    @DisplayName("按仓库过滤时只看到一条腿：中性净额不给数字（null），并在说明里写清原因")
    void singleWarehouseKeepsNetCheckNull() {
        purchaseIn("10", "10");
        transferOut("4");
        transferIn("4", "10");

        TransScopeResponse resp = transScope(null, null, WH1);
        assertAmount("-40", resp.getNeutralAmount());
        assertNull(resp.getNeutralNetCheck(), "仓库维度下中性净额必然非 0，不给出会误读的数字");
        assertNotNull(resp.getNote());
        assertTrue(resp.getNote().contains("按仓库过滤"), resp.getNote());
    }

    @Test
    @DisplayName("没登记过的新类型：进「应记未记」并点名，不静默隐藏")
    void unknownTypeIsReported() {
        purchaseIn("10", "10");
        inventoryService.increase(MATERIAL, WH1, new BigDecimal("1"), new BigDecimal("10"),
                "FOO_BAR", "TEST", null, "TS-FOO-1");

        TransScopeResponse resp = transScope(null, null, null);
        assertEquals(List.of("FOO_BAR"), resp.getUnknownTypes());
        assertAmount("10", resp.getUnbookedAmount());
        assertAmount("100", resp.getBookedAmount());
        TransScopeRow row = rowOf(resp, "FOO_BAR");
        assertEquals(TransTypeScope.UNBOOKED, row.getScope());
        assertFalse(row.isRegistered());
        assertNull(row.getTransTypeName(), "未登记类型没有中文名，页面回落显示原码");
    }

    @Test
    @DisplayName("库存状态转移：算「不记账」，两腿同类型、净额 0，不当漏账")
    void statusTransferIsNeutral() {
        purchaseIn("10", "10");
        inventoryService.transferStatus(MATERIAL, WH1, new BigDecimal("1"),
                "UNRESTRICTED", "QC", "UN_TO_QC", "TEST", null, "TS-QC-1");

        TransScopeResponse resp = transScope(null, null, null);
        assertAmount("0", resp.getNeutralAmount());
        assertAmount("0", resp.getUnbookedAmount());
        assertEquals(TransTypeScope.NEUTRAL, rowOf(resp, "UN_TO_QC").getScope());
        assertEquals(2L, rowOf(resp, "UN_TO_QC").getLineCount(), "源出 + 目标入两条镜像流水");
    }

    @Test
    @DisplayName("M89：只进损益的流水单列一桶，显示真实金额，既不进已记账也不算未记账")
    void finOnlyIsSeparatedAndShowsRealAmount() {
        purchaseIn("10", "10");
        insertFinOnlyFlow("-40");

        TransScopeResponse resp = transScope(null, null, null);
        assertAmount("100", resp.getBookedAmount(), "1405 没有分录，不能算成已记账");
        assertAmount("0", resp.getUnbookedAmount(), "它明明有凭证，不能报成漏账");
        assertAmount("-40", resp.getFinOnlyAmount(), "自检页显示的是真实金额，不是归零后的 0");
        assertEquals(TransTypeScope.FIN_ONLY, rowOf(resp, "COST_REALIZED").getScope());
        assertAmount("-40", rowOf(resp, "COST_REALIZED").getAmount());
        assertTrue(resp.getUnknownTypes().isEmpty(), "已登记的类型不该出现在未登记清单");
        assertTrue(resp.getNote().contains("只进损益"), resp.getNote());
    }

    @Test
    @DisplayName("区间是半开区间：从明天起查不到任何流水")
    void rangeIsHalfOpen() {
        purchaseIn("10", "10");

        TransScopeResponse resp = transScope(TODAY.plusDays(1), TODAY.plusDays(2), null);
        assertTrue(resp.getRows().isEmpty());
        assertAmount("0", resp.getBookedAmount());
        assertAmount("0", resp.getNeutralAmount());
        assertAmount("0", resp.getUnbookedAmount());
    }

    @Test
    @DisplayName("起始日晚于截止日直接 10001，不做静默纠正")
    void fromAfterToRejected() {
        BusinessException ex = assertThrows(BusinessException.class,
                () -> transScope(TODAY, TODAY.minusDays(1), null));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
    }

    // ---------------------------------------------------------------- 估值页同口径

    @Test
    @DisplayName("估值：调拨两腿全仓相抵，neutralAmount 为 0，三段恒等式成立")
    void valuationNeutralNetsToZero() {
        purchaseIn("10", "10");
        transferOut("4");
        transferIn("4", "10");

        ValuationResponse resp = inventoryCostService.valuation(null, null, MATERIAL);
        assertAmount("100", resp.getBookedAmount());
        assertAmount("0", resp.getNeutralAmount());
        assertAmount("0", resp.getUnbookedAmount());
        assertThreeBucketsHold(resp);
    }

    @Test
    @DisplayName("估值按仓库过滤：一条腿落进中性桶，恒等式（已记账+不记账+应记未记 = 本期业务）仍成立")
    void valuationIdentityHoldsPerWarehouse() {
        purchaseIn("10", "10");
        transferOut("4");
        transferIn("4", "10");

        ValuationResponse resp = inventoryCostService.valuation(null, WH1, MATERIAL);
        assertAmount("100", resp.getBookedAmount());
        assertAmount("-40", resp.getNeutralAmount());
        assertAmount("0", resp.getUnbookedAmount());
        assertThreeBucketsHold(resp);
    }

    @Test
    @DisplayName("期初库存既不算已记账、也不算应记未记，更不算不记账：单独扣在一侧")
    void openingExcludedFromEveryBucket() {
        inventoryService.increase(MAT_OPENING, WH1, new BigDecimal("10"), new BigDecimal("10"),
                "OPENING_IN", "STOCK_OPENING", null, "OPEN-2026-12");

        ValuationResponse resp = inventoryCostService.valuation(null, null, MAT_OPENING);
        assertAmount("100", resp.getOpeningInvAmount());
        assertAmount("0", resp.getBookedAmount());
        assertAmount("0", resp.getNeutralAmount());
        assertAmount("0", resp.getUnbookedAmount());
        assertAmount("0", resp.getTotalAmount().subtract(resp.getOpeningInvAmount()));
        assertThreeBucketsHold(resp);
    }

    // ---------------------------------------------------------------- helpers

    private TransScopeResponse transScope(LocalDate from, LocalDate to, Long warehouseId) {
        return transScopeService.scope(from, to, warehouseId);
    }

    private void purchaseIn(String qty, String price) {
        inventoryService.increase(MATERIAL, WH1, new BigDecimal(qty), new BigDecimal(price),
                "PUR_IN", "TEST", null, "TS-PUR-1");
    }

    private void transferOut(String qty) {
        inventoryService.decrease(MATERIAL, WH1, new BigDecimal(qty),
                "TRANSFER_OUT", "TEST", null, "TS-TR-1");
    }

    private void transferIn(String qty, String price) {
        inventoryService.increase(MATERIAL, WH2, new BigDecimal(qty), new BigDecimal(price),
                "TRANSFER_IN", "TEST", null, "TS-TR-1");
    }

    /** 直接落一条「只进损益」流水：走 service 会连带动台账，这里只验证自检口径 */
    private void insertFinOnlyFlow(String amount) {
        jdbc.update("INSERT INTO inv_transaction (id, tenant_id, material_id, warehouse_id, batch_no, trans_type,"
                        + " biz_type, biz_no, quantity, cost_amount, balance_qty, trans_time, stock_status, deleted)"
                        + " VALUES (?, 1, ?, ?, 'DEFAULT', 'COST_REALIZED', 'MES_WORK_ORDER', 'WO-TS-FIN',"
                        + " 0, ?, 0, now(), 'UNRESTRICTED', false)",
                880605L, MATERIAL, WH1, new BigDecimal(amount));
    }

    private TransScopeRow rowOf(TransScopeResponse resp, String type) {
        return resp.getRows().stream()
                .filter(r -> type.equals(r.getTransType()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("自检结果里没有类型 " + type));
    }

    /** 恒等式：三桶合计必须等于「本期业务金额」（= 结存金额 − 期初库存金额） */
    private void assertThreeBucketsHold(ValuationResponse resp) {
        BigDecimal business = resp.getTotalAmount().subtract(resp.getOpeningInvAmount());
        BigDecimal buckets = resp.getBookedAmount().add(resp.getNeutralAmount()).add(resp.getUnbookedAmount());
        assertEquals(0, business.compareTo(buckets),
                "已记账 " + resp.getBookedAmount() + " + 不记账 " + resp.getNeutralAmount()
                        + " + 应记未记 " + resp.getUnbookedAmount() + " ≠ 本期业务 " + business);
    }

    private void assertAmount(String expected, BigDecimal actual, String message) {
        assertNotNull(actual, message);
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                message + "：期望 " + expected + "，实际 " + actual);
    }

    private void assertAmount(String expected, BigDecimal actual) {
        assertNotNull(actual);
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                "期望 " + expected + "，实际 " + actual);
    }

    private void material(Long id, String code, String name) {
        if (materialMapper.selectById(id) != null) {
            return;
        }
        BaseMaterial m = new BaseMaterial();
        m.setId(id);
        m.setCode(code);
        m.setName(name);
        m.setUnit("PCS");
        m.setStatus("ENABLED");
        m.setDeleted(false);
        materialMapper.insert(m);
    }

    private void warehouse(Long id, String code, String name) {
        if (warehouseMapper.selectById(id) != null) {
            return;
        }
        BaseWarehouse w = new BaseWarehouse();
        w.setId(id);
        w.setCode(code);
        w.setName(name);
        w.setStatus("ENABLED");
        w.setDeleted(false);
        warehouseMapper.insert(w);
    }
}
