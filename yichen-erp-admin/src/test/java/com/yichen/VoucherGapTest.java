package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.mapper.FinVoucherMapper;
import com.yichen.finance.service.FinanceService;
import com.yichen.finance.service.StockOpeningGlAdapter;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.service.InventoryService;
import com.yichen.report.dto.VoucherGapBucket;
import com.yichen.report.dto.VoucherGapResponse;
import com.yichen.report.dto.VoucherGapRow;
import com.yichen.report.mapper.InventoryCostMapper;
import com.yichen.report.service.VoucherGapService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M57 单据级「业务单 ↔ 存货凭证」缺口对账（docs/voucher-gap-reconcile-design.md）。
 *
 * <p>锁死的口径：
 * <ul>
 *   <li>对账键是 (业务族, biz_id)，裸 biz_id 跨族会撞号（真机把 896.2 虚增成 2,106.62）；</li>
 *   <li>只对「已记账」流水，调拨/状态转移/期初不参与；</li>
 *   <li>凭证只算 POSTED，VOID 单列（作废了库存没回滚是真错账）；</li>
 *   <li>biz_id 空（流水 NULL / 凭证 0）按族汇总成 UNKEYED，不摊给具体单据；</li>
 *   <li>Σ缺口 必须等于估值表的 bookedVariance，否则抛 10005。</li>
 * </ul>
 */
class VoucherGapTest extends PostgresIntegrationTest {

    private static final Long MAT = 880701L;
    private static final Long WH = 880702L;
    private static final LocalDate TODAY = LocalDate.now();

    @Autowired private InventoryService inventoryService;
    @Autowired private FinanceService financeService;
    @Autowired private FinVoucherMapper voucherMapper;
    @Autowired private VoucherGapService gapService;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("DELETE FROM inv_transaction WHERE material_id = ?", MAT);
        jdbc.update("DELETE FROM inv_stock WHERE material_id = ?", MAT);
        jdbc.update("DELETE FROM inv_stock_daily WHERE material_id = ?", MAT);
        // 本类造的凭证 biz_id 段固定，避免与其它测试类互相干扰
        jdbc.update("DELETE FROM fin_voucher_line WHERE voucher_id IN "
                + "(SELECT id FROM fin_voucher WHERE biz_type IN "
                + "('PURCHASE_RECEIVE','SALES_DELIVERY','COST_ADJUST','PROD_ISSUE','PROD_RECEIPT','MANUAL_ADJUST') "
                + "AND biz_id BETWEEN 880700 AND 880799)");
        jdbc.update("DELETE FROM fin_voucher WHERE biz_type IN "
                + "('PURCHASE_RECEIVE','SALES_DELIVERY','COST_ADJUST','PROD_ISSUE','PROD_RECEIPT','MANUAL_ADJUST') "
                + "AND biz_id BETWEEN 880700 AND 880799");
        seedMaterial();
        seedWarehouse();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- 基本五类

    @Test
    @DisplayName("一致：库存与凭证金额相同，不出现在缺口明细，分档里记一条 MATCHED")
    void matchedDocDisappears() {
        inventoryService.increase(MAT, WH, new BigDecimal("10"), new BigDecimal("10"),
                "PUR_IN", "PURCHASE_RECEIVE", 880710L, "VG-RK-1");
        voucher("PURCHASE_RECEIVE", 880710L, "VG-RK-1", "100", TODAY);

        VoucherGapResponse resp = gap(null, null, null);
        assertTrue(resp.getRows().isEmpty(), "一致的单据不进缺口明细：" + resp.getRows());
        assertEquals(1L, resp.getMatchedCount());
        assertEquals(0L, resp.getMismatchedCount());
        assertEquals(1L, resp.getDocCount());
        assertAmount("0", resp.getGapAmount());
        assertAmount("0", resp.getBookedVariance());
        assertTrue(resp.isReconciled());
        assertEquals(1L, bucket(resp, VoucherGapService.MATCHED).getDocCount());
        assertNull(bucket(resp, VoucherGapService.MISSING));
    }

    @Test
    @DisplayName("缺凭证：有流水、没凭证 → MISSING，差额 = 总账 − 库存（负数），且等于估值差异")
    void missingVoucher() {
        inventoryService.increase(MAT, WH, new BigDecimal("10"), new BigDecimal("10"),
                "PUR_IN", "PURCHASE_RECEIVE", 880711L, "VG-RK-2");

        VoucherGapResponse resp = gap(null, null, null);
        VoucherGapRow row = single(resp, VoucherGapService.MISSING);
        assertEquals("VG-RK-2", row.getBizNo());
        assertEquals("采购入库", row.getFamilyName());
        assertAmount("100", row.getInvAmount());
        assertAmount("0", row.getGlAmount());
        assertAmount("-100", row.getDiff());
        assertNull(row.getVoucherStatus());
        // 单据清单与估值表互为证明（D6）
        assertAmount("-100", resp.getGapAmount());
        assertAmount("-100", resp.getBookedVariance());
        assertTrue(resp.isReconciled());
        assertAmount("-100", bucket(resp, VoucherGapService.MISSING).getDiff());
        assertEquals(1L, resp.getMismatchedCount());
    }

    @Test
    @DisplayName("凭证已作废：作废了库存没回滚 → VOIDED（不是 MISSING），金额仍计入缺口")
    void voidedVoucher() {
        inventoryService.increase(MAT, WH, new BigDecimal("10"), new BigDecimal("10"),
                "PUR_IN", "PURCHASE_RECEIVE", 880712L, "VG-RK-3");
        FinVoucher voucher = voucher("PURCHASE_RECEIVE", 880712L, "VG-RK-3", "100", TODAY);
        // 造数直改 status：M131 的 D1 守卫已禁止裸冲销带业务载体的凭证（PURCHASE_RECEIVE 在列），
        // 本用例要的是「VOID 凭证仍占着 (族, biz_id) 这个坑」的既成事实，不是「冲销动作怎么走」
        jdbc.update("UPDATE fin_voucher SET status = 'VOID' WHERE id = ?", voucher.getId());

        VoucherGapResponse resp = gap(null, null, null);
        VoucherGapRow row = single(resp, VoucherGapService.VOIDED);
        assertEquals("VOID", row.getVoucherStatus());
        assertNotNull(row.getVoucherNos(), "作废凭证也要能看到凭证号，否则没法去查");
        assertAmount("0", row.getGlAmount());
        assertAmount("-100", row.getDiff());
        assertAmount("-100", resp.getGapAmount());
        assertTrue(resp.isReconciled());
    }

    @Test
    @DisplayName("无库存流水：只有凭证（成本重估） → ORPHAN，差额 = 凭证金额")
    void orphanVoucher() {
        voucher("COST_ADJUST", 880713L, "VG-ADJ-1", "-4", TODAY);

        VoucherGapResponse resp = gap(null, null, null);
        VoucherGapRow row = single(resp, VoucherGapService.ORPHAN);
        assertEquals("成本重估", row.getFamilyName());
        assertAmount("0", row.getInvAmount());
        assertAmount("-4", row.getGlAmount());
        assertAmount("-4", row.getDiff());
        assertAmount("-4", resp.getGapAmount());
        assertTrue(resp.isReconciled());
    }

    @Test
    @DisplayName("金额不一致：两侧都有但金额不同 → AMOUNT_DIFF，差额落在缺口里")
    void amountDiff() {
        inventoryService.increase(MAT, WH, new BigDecimal("10"), new BigDecimal("10"),
                "PUR_IN", "PURCHASE_RECEIVE", 880714L, "VG-RK-4");
        voucher("PURCHASE_RECEIVE", 880714L, "VG-RK-4", "90", TODAY);

        VoucherGapResponse resp = gap(null, null, null);
        VoucherGapRow row = single(resp, VoucherGapService.AMOUNT_DIFF);
        assertAmount("100", row.getInvAmount());
        assertAmount("90", row.getGlAmount());
        assertAmount("-10", row.getDiff());
        assertAmount("-10", resp.getGapAmount());
        assertTrue(resp.isReconciled());
    }

    // ---------------------------------------------------------------- 口径边界

    @Test
    @DisplayName("调拨一对腿与期初流水不参与：本来就不出凭证，不能报成缺口")
    void neutralAndOpeningExcluded() {
        inventoryService.increase(MAT, WH, new BigDecimal("10"), new BigDecimal("10"),
                "PUR_IN", "PURCHASE_RECEIVE", 880715L, "VG-RK-5");
        voucher("PURCHASE_RECEIVE", 880715L, "VG-RK-5", "100", TODAY);
        inventoryService.decrease(MAT, WH, new BigDecimal("4"), "TRANSFER_OUT", "TRANSFER", 880716L, "VG-TR-1");
        inventoryService.increase(MAT, WH, new BigDecimal("4"), new BigDecimal("10"),
                "TRANSFER_IN", "TRANSFER", 880716L, "VG-TR-1");
        inventoryService.increase(MAT, WH, new BigDecimal("5"), new BigDecimal("10"),
                "OPENING_IN", "STOCK_OPENING", 880717L, "VG-OPEN-1");

        VoucherGapResponse resp = gap(null, null, null);
        assertTrue(resp.getRows().isEmpty(), "调拨/期初不该出现在缺口明细：" + resp.getRows());
        assertEquals(1L, resp.getMatchedCount(), "只有采购入库那张单参与对账");
        assertAmount("0", resp.getGapAmount());
        assertTrue(resp.isReconciled());
    }

    @Test
    @DisplayName("无业务单号：流水 biz_id 为空、凭证 biz_id 为 0，按族汇总成一行且不误报缺口")
    void unkeyedFamilyIsAggregated() {
        // 手工库存修正：流水侧没有 biz_id（NULL），凭证侧 NOT NULL 只能填 0
        inventoryService.increase(MAT, WH, new BigDecimal("3"), new BigDecimal("10"),
                "OTHER_IN", "MANUAL_ADJUST", null, null);
        voucher("MANUAL_ADJUST", 0L, null, "30", TODAY);

        VoucherGapResponse resp = gap(null, null, null);
        VoucherGapRow row = single(resp, VoucherGapService.UNKEYED);
        assertEquals("MANUAL_ADJUST", row.getFamily(), "按族汇总，不是一个大杂烩桶");
        assertEquals("库存修正", row.getFamilyName());
        assertNull(row.getBizId());
        assertAmount("30", row.getInvAmount());
        assertAmount("30", row.getGlAmount());
        assertAmount("0", row.getDiff());
        assertAmount("0", resp.getGapAmount());
        assertEquals(0L, resp.getMismatchedCount(), "两侧相等不算缺口");
        assertTrue(resp.isReconciled());
    }

    @Test
    @DisplayName("手工修正的补账凭证带 BACKFILL-<id> 单号：仍归到同一行「无业务单号」，不另造假缺口")
    void manualAdjustBackfillVoucherStaysUnkeyed() {
        // 真机实证：库存修正流水 biz_id 一律为空，M42 补账凭证却带 biz_id 与 BACKFILL-<id> 单号。
        // 若按单号逐条对，同一笔业务会拆成「无单号 1,214.12」+「无库存流水 1,320.00」两条，看着像真错账
        inventoryService.increase(MAT, WH, new BigDecimal("3"), new BigDecimal("10"),
                "OTHER_IN", "MANUAL_ADJUST", null, null);
        voucher("MANUAL_ADJUST", 880740L, "BACKFILL-880740", "20", TODAY);
        voucher("MANUAL_ADJUST", 0L, null, "10", TODAY);

        VoucherGapResponse resp = gap(null, null, null);
        assertEquals(1, resp.getRows().size(), "只该有一行无单号汇总：" + resp.getRows());
        VoucherGapRow row = single(resp, VoucherGapService.UNKEYED);
        assertEquals("MANUAL_ADJUST", row.getFamily());
        assertAmount("30", row.getInvAmount());
        assertAmount("30", row.getGlAmount());
        assertAmount("0", row.getDiff());
        assertAmount("0", resp.getGapAmount());
        assertTrue(resp.isReconciled());
    }

    @Test
    @DisplayName("金额为 0 的缺凭证单不报：无成本价的入库不需要凭证，报了只是噪声")
    void zeroAmountMissingIsSilent() {
        inventoryService.increase(MAT, WH, new BigDecimal("5"), BigDecimal.ZERO,
                "PUR_IN", "PURCHASE_RECEIVE", 880750L, "VG-RK-ZERO");

        VoucherGapResponse resp = gap(null, null, null);
        assertTrue(resp.getRows().isEmpty(), "0 金额缺凭证不该进明细：" + resp.getRows());
        assertEquals(0L, resp.getMismatchedCount());
        assertAmount("0", resp.getGapAmount());
        assertTrue(resp.isReconciled());
    }

    @Test
    @DisplayName("生产成本重估：流水挂在工单上、凭证挂在重估单上，两侧归到 COST_ADJUST 按族核对，不造假缺口")
    void productionCostAdjustIsKeyedByFamily() {
        inventoryService.increase(MAT, WH, new BigDecimal("10"), new BigDecimal("10"),
                "PUR_IN", "PURCHASE_RECEIVE", 880751L, "VG-RK-10");
        voucher("PURCHASE_RECEIVE", 880751L, "VG-RK-10", "100", TODAY);
        // 工单上的成本重估流水（trans_type = COST_ADJ，数量 0、只调金额，biz_type 仍是工单）
        inventoryService.adjustCost(MAT, WH, InventoryService.BATCH_DEFAULT, new BigDecimal("10"),
                new BigDecimal("10"), new BigDecimal("9.63"),
                "COST_ADJ", "MES_WORK_ORDER", 880752L, "VG-WO-CA", "M57 测试重估");
        // 凭证挂在重估单上（biz_type = COST_ADJUST，id 与工单不同）
        voucher("COST_ADJUST", 880753L, "VG-CA-1", "-3.7", TODAY);

        VoucherGapResponse resp = gap(null, null, null);
        assertEquals(1, resp.getRows().size(), "只该有一条成本重估的无单号汇总：" + resp.getRows());
        VoucherGapRow row = single(resp, VoucherGapService.UNKEYED);
        assertEquals("COST_ADJUST", row.getFamily());
        assertAmount("-3.7", row.getInvAmount());
        assertAmount("-3.7", row.getGlAmount());
        assertAmount("0", row.getDiff());
        assertAmount("0", resp.getGapAmount());
        assertTrue(resp.isReconciled());
    }

    // ---------------------------------------------------------------- 族映射
    @Test
    @DisplayName("生产族：工单的领料与完工两侧名字不同（MES_WORK_ORDER ↔ PROD_ISSUE/PROD_RECEIPT），仍归一张单")
    void productionFamilyMergesBothSides() {
        inventoryService.increase(MAT, WH, new BigDecimal("20"), new BigDecimal("10"),
                "PUR_IN", "PURCHASE_RECEIVE", 880718L, "VG-RK-6");
        voucher("PURCHASE_RECEIVE", 880718L, "VG-RK-6", "200", TODAY);
        // 同一张工单：领料 −100、完工 +200
        inventoryService.decrease(MAT, WH, new BigDecimal("10"), "MES_OUT", "MES_WORK_ORDER", 880719L, "VG-WO-1");
        inventoryService.increase(MAT, WH, new BigDecimal("20"), new BigDecimal("10"),
                "MES_IN", "MES_WORK_ORDER", 880719L, "VG-WO-1");
        voucher("PROD_ISSUE", 880719L, "VG-WO-1", "-100", TODAY);
        voucher("PROD_RECEIPT", 880719L, "VG-WO-1", "200", TODAY);

        VoucherGapResponse resp = gap(null, null, null);
        assertEquals(2L, resp.getMatchedCount(), "采购入库 + 工单各一对");
        assertEquals(2L, resp.getDocCount(), "工单的领料/完工归成一张单，不是两张");
        assertTrue(resp.getRows().isEmpty(), resp.getRows().toString());
        assertAmount("0", resp.getGapAmount());
    }

    @Test
    @DisplayName("跨族撞号：同一 id 出现在两个族里，各对各的，不互相抵消（裸 biz_id 会抵消成「一致」）")
    void sameIdAcrossFamiliesDoesNotCancel() {
        inventoryService.increase(MAT, WH, new BigDecimal("10"), new BigDecimal("10"),
                "PUR_IN", "PURCHASE_RECEIVE", 880720L, "VG-RK-7");
        voucher("PURCHASE_RECEIVE", 880720L, "VG-RK-7", "100", TODAY);
        inventoryService.decrease(MAT, WH, new BigDecimal("10"), "MES_OUT", "MES_WORK_ORDER", 880720L, "VG-WO-2");
        voucher("PROD_ISSUE", 880720L, "VG-WO-2", "-100", TODAY);

        VoucherGapResponse resp = gap(null, null, null);
        assertEquals(2L, resp.getDocCount(), "同一 id 在两个族各算一张单");
        assertEquals(2L, resp.getMatchedCount());
        assertTrue(resp.getRows().isEmpty());
        assertAmount("0", resp.getGapAmount());

        // 反证：只把族过滤关掉也无法掩盖——两侧金额本就有正负，裸 id 相加会是 0 而这里应各对各
        List<String> families = resp.getBuckets().stream().map(VoucherGapBucket::getStatus).toList();
        assertTrue(families.contains(VoucherGapService.MATCHED));
    }

    // ---------------------------------------------------------------- 时点与族过滤

    @Test
    @DisplayName("截止日截断：流水在 asOf 之前、凭证在 asOf 之后 → 该单在 asOf 时点是 MISSING")
    void asOfCutsVoucherOff() {
        inventoryService.increase(MAT, WH, new BigDecimal("10"), new BigDecimal("10"),
                "PUR_IN", "PURCHASE_RECEIVE", 880721L, "VG-RK-8");
        jdbc.update("UPDATE inv_transaction SET trans_time = ? WHERE biz_no = ?",
                java.sql.Timestamp.valueOf(TODAY.minusDays(2).atStartOfDay()), "VG-RK-8");
        voucher("PURCHASE_RECEIVE", 880721L, "VG-RK-8", "100", TODAY);

        VoucherGapResponse before = gap(TODAY.minusDays(1), null, null);
        VoucherGapRow row = single(before, VoucherGapService.MISSING);
        assertEquals("VG-RK-8", row.getBizNo());
        assertAmount("-100", before.getGapAmount());
        assertTrue(before.isReconciled());

        VoucherGapResponse after = gap(TODAY, null, null);
        assertTrue(after.getRows().isEmpty(), "凭证到了之后两侧一致");
        assertAmount("0", after.getGapAmount());

        VoucherGapResponse tooEarly = gap(TODAY.minusDays(3), null, null);
        assertEquals(0L, tooEarly.getDocCount());
        assertAmount("0", tooEarly.getGapAmount());
    }

    @Test
    @DisplayName("按族过滤：只算该族，且不与全账套估值差异比对（bookedVariance 为 null）")
    void familyFilterSkipsGlobalReconcile() {
        inventoryService.increase(MAT, WH, new BigDecimal("10"), new BigDecimal("10"),
                "PUR_IN", "PURCHASE_RECEIVE", 880722L, "VG-RK-9");
        inventoryService.decrease(MAT, WH, new BigDecimal("2"), "SALE_OUT", "SALES_DELIVERY", 880723L, "VG-SD-1");

        VoucherGapResponse all = gap(null, null, null);
        assertAmount("-80", all.getGapAmount());
        assertTrue(all.isReconciled());

        VoucherGapResponse purchaseOnly = gap(null, "PURCHASE_RECEIVE", null);
        assertEquals(1L, purchaseOnly.getDocCount());
        assertAmount("-100", purchaseOnly.getGapAmount());
        assertNull(purchaseOnly.getBookedVariance(), "单族缺口不该跟全账套差异比");
        assertFalse(purchaseOnly.isReconciled());
        assertTrue(purchaseOnly.getNote().contains("PURCHASE_RECEIVE"), purchaseOnly.getNote());

        VoucherGapResponse salesOnly = gap(null, "SALES_DELIVERY", null);
        assertAmount("20", salesOnly.getGapAmount());
    }

    @Test
    @DisplayName("明细截断：limit 只砍明细，分档汇总与缺口合计仍是全量")
    void limitTruncatesDetailOnly() {
        for (int i = 0; i < 3; i++) {
            inventoryService.increase(MAT, WH, new BigDecimal("1"), new BigDecimal("10"),
                    "PUR_IN", "PURCHASE_RECEIVE", 880730L + i, "VG-RK-T" + i);
        }

        VoucherGapResponse resp = gap(null, null, 2);
        assertTrue(resp.isTruncated());
        assertEquals(2, resp.getRows().size());
        assertEquals(3L, bucket(resp, VoucherGapService.MISSING).getDocCount(), "汇总仍是 3 张单");
        assertAmount("-30", resp.getGapAmount());
    }

    @Test
    @DisplayName("存货科目字面量与 finance 的唯一来源一致（改一处忘另一处当场红）")
    void stockSubjectLiteralMatchesFinance() {
        List<String> fromSql = Arrays.stream(InventoryCostMapper.STOCK_SUBJECT_SQL.split(","))
                .map(s -> s.replace("'", "").trim())
                .collect(Collectors.toList());
        assertEquals(StockOpeningGlAdapter.STOCK_SUBJECTS.stream().sorted().toList(),
                fromSql.stream().sorted().toList(),
                "InventoryCostMapper.STOCK_SUBJECT_SQL 必须与 StockOpeningGlAdapter.STOCK_SUBJECTS 相同");
    }

    // ---------------------------------------------------------------- helpers

    private VoucherGapResponse gap(LocalDate asOf, String family, Integer limit) {
        return gapService.reconcile(asOf, family, limit);
    }

    private VoucherGapRow single(VoucherGapResponse resp, String status) {
        List<VoucherGapRow> rows = resp.getRows().stream()
                .filter(r -> status.equals(r.getStatus()))
                .toList();
        assertEquals(1, rows.size(), "期望恰好一条 " + status + "，实际：" + resp.getRows());
        return rows.get(0);
    }

    private VoucherGapBucket bucket(VoucherGapResponse resp, String status) {
        return resp.getBuckets().stream()
                .filter(b -> status.equals(b.getStatus()))
                .findFirst()
                .orElse(null);
    }

    /** 金额为正：借 1405；为负：贷 1405（对方科目取 6602 管理费用，凑平即可） */
    private FinVoucher voucher(String bizType, Long bizId, String bizNo, String amount, LocalDate date) {
        BigDecimal value = new BigDecimal(amount);
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(bizType);
        req.setBizId(bizId);
        req.setBizNo(bizNo);
        req.setVoucherDate(date);
        req.setRemark("M57 缺口对账测试凭证");
        if (value.signum() >= 0) {
            req.setLines(List.of(
                    line("借：存货", "1405", value, null),
                    line("贷：应付", "2202", null, value)));
        } else {
            BigDecimal abs = value.abs();
            req.setLines(List.of(
                    line("借：管理费用", "6602", abs, null),
                    line("贷：存货", "1405", null, abs)));
        }
        return financeService.post(req);
    }

    private VoucherPostRequest.Line line(String summary, String subjectCode, BigDecimal debit, BigDecimal credit) {
        VoucherPostRequest.Line line = new VoucherPostRequest.Line();
        line.setSummary(summary);
        line.setSubjectCode(subjectCode);
        line.setDebitAmount(debit);
        line.setCreditAmount(credit);
        return line;
    }

    private void seedMaterial() {
        if (materialMapper.selectById(MAT) != null) {
            return;
        }
        BaseMaterial m = new BaseMaterial();
        m.setId(MAT);
        m.setCode("VG-MAT");
        m.setName("缺口对账测试料");
        m.setUnit("PCS");
        m.setStatus("ENABLED");
        m.setDeleted(false);
        materialMapper.insert(m);
    }

    private void seedWarehouse() {
        if (warehouseMapper.selectById(WH) != null) {
            return;
        }
        BaseWarehouse w = new BaseWarehouse();
        w.setId(WH);
        w.setCode("VG-WH");
        w.setName("缺口对账测试仓");
        w.setStatus("ENABLED");
        w.setDeleted(false);
        warehouseMapper.insert(w);
    }

    private static void assertAmount(String expected, BigDecimal actual) {
        assertNotNull(actual);
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                "期望 " + expected + "，实际 " + actual.toPlainString());
    }
}
