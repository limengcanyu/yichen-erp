package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.finance.mapper.ImpairmentMapper;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.dto.LedgerReconcileLineView;
import com.yichen.inventory.dto.LedgerReconcileView;
import com.yichen.inventory.service.InvCostAdjustService;
import com.yichen.inventory.service.LedgerReconcileService;
import com.yichen.openapi.dto.StockWriteRequest;
import com.yichen.openapi.service.OpenApiWriteService;
import com.yichen.report.dto.CostLedgerLine;
import com.yichen.report.dto.CostLedgerResponse;
import com.yichen.report.dto.TransScopeResponse;
import com.yichen.report.dto.TransScopeRow;
import com.yichen.report.dto.ValuationResponse;
import com.yichen.report.mapper.ProductionCostSummaryMapper;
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
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M89 已实现成本差异的流水口径（设计见 {@code docs/cost-realized-flow-design.md} §7）。
 *
 * <p>问题背景：{@code adjustFullyRealized}（批次已全部发出）的重估凭证是「借 6401 / 贷 5002」，
 * 1405 一分没动，但流水类型写成了 {@code COST_ADJ}，于是「流水回放」把这笔钱当成存货增加，
 * 台账 / 回放 / 总账三本账永远差这一截（真机 33 条 752.1369）。
 *
 * <p>所以新增只进损益的类型 {@code COST_REALIZED} 与第四桶 {@code FIN_ONLY}：
 * 有凭证、不动存货、不算未记账。本类守的是「一处归零、四处认全」——
 * 三份 {@code SIGNED_AMOUNT} 副本、三份 {@code effectiveAdjustments} 副本都要同改，
 * 漏一处不会让任何一个用例变红，只会让某个页面上的数字悄悄不对。
 */
class CostRealizedFlowTest extends PostgresIntegrationTest {

    private static final String APP_KEY = "ak_cost_realized_test";
    private static final Long MATERIAL = 880701L;
    private static final Long WAREHOUSE = 880702L;

    @Autowired private OpenApiWriteService writeService;
    @Autowired private InvCostAdjustService costAdjustService;
    @Autowired private InventoryCostService inventoryCostService;
    @Autowired private TransScopeService transScopeService;
    @Autowired private LedgerReconcileService ledgerReconcileService;
    @Autowired private ProductionCostSummaryMapper receiptMapper;
    @Autowired private ImpairmentMapper impairmentMapper;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        material(MATERIAL, "CR-TEST-MAT", "已实现差额测试成品");
        warehouse(WAREHOUSE, "CR-TEST-WH", "已实现差额测试仓");
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- 口径本体

    @Test
    @DisplayName("1. 批次发完后重估：落的是 COST_REALIZED（数量 0、金额为差额），不是 COST_ADJ")
    void fullyShippedWritesRealizedFlow() {
        inbound("CR-IN-1", "2", "10", null, "WO-CR-0001");
        outbound("CR-OUT-1", "2", null);
        adjust("WO-CR-0001", "30");

        List<Map<String, Object>> flows = adjustFlows(MATERIAL);
        assertEquals(1, flows.size(), "只有一条重估流水：" + flows);
        assertEquals("COST_REALIZED", flows.get(0).get("trans_type"));
        assertAmount("0", (BigDecimal) flows.get(0).get("quantity"), "数量 0：只调金额");
        assertAmount("10", (BigDecimal) flows.get(0).get("cost_amount"), "差额 30 − 20");
        assertEquals("WO-CR-0001", flows.get(0).get("biz_no"), "仍挂在工单上，追溯链不断");
    }

    @Test
    @DisplayName("2. 这笔流水不进结存：估值表的总额与台账都不受影响")
    void realizedFlowNotInValuation() {
        inbound("CR-IN-2", "2", "10", null, "WO-CR-0002");
        outbound("CR-OUT-2", "2", null);
        BigDecimal before = valuationTotal(MATERIAL);

        adjust("WO-CR-0002", "30");

        assertAmount("0", before, "重估前：全部发出，结存 0");
        assertAmount("0", valuationTotal(MATERIAL), "重估后仍是 0——已实现差额没有金额载体");
        assertAmount("0", stockAmount(MATERIAL), "台账也不动");
    }

    @Test
    @DisplayName("3. 只进损益：booked / unbooked 都不含它，finOnly 等于差额，自检行 scope=FIN_ONLY")
    void realizedFlowIsFinOnlyInScope() {
        inbound("CR-IN-3", "2", "10", null, "WO-CR-0003");
        outbound("CR-OUT-3", "2", null);
        adjust("WO-CR-0003", "30");

        TransScopeResponse resp = transScopeService.scope(null, null, null);
        assertAmount("0", resp.getBookedAmount(), "1405 没有分录，不能算成已记账");
        assertAmount("0", resp.getUnbookedAmount(), "它明明有凭证，不能报成漏账");
        assertAmount("10", resp.getFinOnlyAmount(), "自检页显示的是真实金额（自检取数用未归零的表达式）");
        TransScopeRow row = rowOf(resp, "COST_REALIZED");
        assertEquals(TransTypeScope.FIN_ONLY, row.getScope(), "第四桶必须有显式分支，不能掉进 default");
        assertTrue(row.isRegistered());
    }

    @Test
    @DisplayName("4. 凭证仍是「借 6401 / 贷 5002」：存货科目一行都不能出现")
    void voucherHasNoStockSubject() {
        inbound("CR-IN-4", "2", "10", null, "WO-CR-0004");
        outbound("CR-OUT-4", "2", null);
        adjust("WO-CR-0004", "30");

        List<Map<String, Object>> lines = jdbc.queryForList(
                "SELECT l.subject_code, l.debit_amount, l.credit_amount FROM fin_voucher_line l"
                        + " JOIN fin_voucher v ON v.id = l.voucher_id"
                        + " WHERE v.biz_type = 'COST_ADJUST' ORDER BY l.line_no");
        Set<String> subjects = lines.stream().map(l -> (String) l.get("subject_code"))
                .collect(Collectors.toSet());
        assertEquals(Set.of("6401", "5002"), subjects, "实际分录：" + lines);
        BigDecimal debit = lines.stream().map(l -> nz((BigDecimal) l.get("debit_amount")))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal credit = lines.stream().map(l -> nz((BigDecimal) l.get("credit_amount")))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        assertAmount("10", debit, "借 6401 10");
        assertEquals(0, debit.compareTo(credit), "借贷必须平衡");
    }

    @Test
    @DisplayName("5. 明细账照常列出该行，但行金额 0、结存金额不变（中文名不能缺）")
    void ledgerListsRowButBalanceUnchanged() {
        inbound("CR-IN-5", "2", "10", null, "WO-CR-0005");
        outbound("CR-OUT-5", "2", null);
        BigDecimal before = closingAmount(MATERIAL);
        adjust("WO-CR-0005", "30");

        CostLedgerResponse ledger = inventoryCostService.costLedger(MATERIAL, WAREHOUSE, null, null, null);
        CostLedgerLine line = ledger.getLines().stream()
                .filter(l -> "COST_REALIZED".equals(l.getTransType()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("明细账没有列出该流水：" + ledger.getLines()));
        assertAmount("0", line.getCostAmount(), "行金额记 0：它不进结存");
        assertAmount(before.toPlainString(), ledger.getClosingAmount(), "结存金额不受影响");
        assertEquals("成本差异结转", line.getTransTypeName(), "坑 39：不能露出原始码");
    }

    @Test
    @DisplayName("6. 类型登记完整：scopeOf=FIN_ONLY、已登记、有中文名、不影响结存")
    void realizedTypeFullyRegistered() {
        assertEquals(TransTypeScope.FIN_ONLY, TransTypeScope.scopeOf("COST_REALIZED"));
        assertTrue(TransTypeScope.registered("COST_REALIZED"));
        assertFalse(TransTypeScope.affectsStock("COST_REALIZED"));
        assertEquals("成本差异结转", TransTypeScope.labelOf("COST_REALIZED"));
        assertTrue(TransTypeScope.FIN_ONLY_TYPES.contains("COST_REALIZED"));
        assertFalse(TransTypeScope.BOOKED_TYPES.contains("COST_REALIZED"), "不能同时进两个桶");
    }

    @Test
    @DisplayName("7. 口径恒等式仍成立：已记账 + 不记账 + 应记未记 = 本期业务，只进损益不入等式")
    void threeBucketsIdentityHoldsWithFinOnly() {
        inbound("CR-IN-7", "4", "10", "B7A", "WO-CR-0007");     // 在库 40
        inbound("CR-IN-7b", "2", "10", "B7B", "WO-CR-0007b");   // 发完 20
        outbound("CR-OUT-7", "2", "B7B");
        adjust("WO-CR-0007b", "30");                            // +10 → COST_REALIZED

        ValuationResponse resp = inventoryCostService.valuation(null, null, MATERIAL);
        BigDecimal business = resp.getTotalAmount().subtract(resp.getOpeningInvAmount());
        BigDecimal buckets = resp.getBookedAmount().add(resp.getNeutralAmount())
                .add(resp.getUnbookedAmount());
        assertEquals(0, business.compareTo(buckets),
                "本期业务 " + business + " ≠ 三桶合计 " + buckets);
        assertAmount("40", resp.getTotalAmount(), "只有留在库的那 40");
        assertAmount("0", resp.getUnbookedAmount(), "只进损益的 10 不能被算成漏账");
        assertAmount("40", resp.getBookedAmount(), "MES_IN 60 − SALE_OUT 20 = 40");
    }

    @Test
    @DisplayName("8. 重复重估不双算：T1 落 10，再抬到 T2 只再落 T2−T1")
    void repeatedRevalueDoesNotDoubleCount() {
        inbound("CR-IN-8", "2", "10", null, "WO-CR-0008");
        outbound("CR-OUT-8", "2", null);
        adjust("WO-CR-0008", "30");    // +10
        adjust("WO-CR-0008", "50");    // 再 +20

        List<Map<String, Object>> flows = adjustFlows(MATERIAL);
        assertEquals(2, flows.size(), "两条流水：" + flows);
        assertAmount("10", (BigDecimal) flows.get(0).get("cost_amount"), "第一条 T1");
        assertAmount("20", (BigDecimal) flows.get(1).get("cost_amount"),
                "第二条是 T2 − T1，不是 T2（否则双算，设计 D5）");

        List<BigDecimal> realized = jdbc.queryForList(
                "SELECT realized_diff_amount FROM inv_cost_adjust WHERE work_order_no = 'WO-CR-0008'"
                        + " ORDER BY id", BigDecimal.class);
        assertEquals(2, realized.size());
        assertAmount("10", realized.get(0));
        assertAmount("20", realized.get(1));
        assertEquals(0, new BigDecimal("30").compareTo(realized.get(0).add(realized.get(1))),
                "两张单的已实现差额之和 = 50 − 20");
    }

    @Test
    @DisplayName("9. M130：批次部分发出走 adjustOne，必须落**两笔**流水（在库 COST_ADJ + 已销 COST_REALIZED）")
    void partiallyShippedWritesBothParts() {
        inbound("CR-IN-9", "4", "10", null, "WO-CR-0009");   // 40
        outbound("CR-OUT-9", "1", null);                      // 在手 3
        adjust("WO-CR-0009", "80");                           // 目标 80，差 +40

        List<Map<String, Object>> flows = adjustFlows(MATERIAL);
        assertEquals(2, flows.size(), "M130 前只有 COST_ADJ（已销那半截永不落流水，每结一次账长一批缺口）："
                + flows);
        Map<String, BigDecimal> amounts = flows.stream().collect(Collectors.toMap(
                f -> (String) f.get("trans_type"), f -> nz((BigDecimal) f.get("cost_amount"))));
        assertAmount("30", amounts.get("COST_ADJ"), "在手 3/4 × 40 = 30");
        assertAmount("10", amounts.get("COST_REALIZED"), "已销 1/4 × 40 = 10（此前只写在单据字段上）");
        // biz_id 都指向同一条入库流水；biz_no 一个是工单号（adjustCost 写的）、一个是重估单号
        Set<Object> bizIds = flows.stream().map(f -> f.get("biz_id")).collect(Collectors.toSet());
        assertEquals(1, bizIds.size(), "两笔流水必须挂在同一条入库流水上：" + flows);
        String realizedBizNo = (String) flows.stream()
                .filter(f -> "COST_REALIZED".equals(f.get("trans_type")))
                .findFirst().orElseThrow().get("biz_no");
        assertTrue(realizedBizNo.startsWith("CA"), "已实现流水的 biz_no 必须是重估单号（M129 对照认这个），实际 "
                + realizedBizNo);
        assertAmount("60", stockAmount(MATERIAL), "40 − 出库 1 件按旧价 10 + 在库差额 30 = 60（3 件 × 新价 20）");
    }

    @Test
    @DisplayName("9b. M130：部分出库单三列必须相等（单据应记 = Σ流水 = 凭证 5002 净额）")
    void partialDocFlowMatchesVoucher() {
        inbound("CR-IN-9B", "4", "10", null, "WO-CR-009B");
        outbound("CR-OUT-9B", "1", null);
        adjust("WO-CR-009B", "80");

        BigDecimal expected = jdbc.queryForObject("SELECT diff_amount + realized_diff_amount"
                + " FROM inv_cost_adjust WHERE work_order_no = 'WO-CR-009B'", BigDecimal.class);
        BigDecimal flowSum = jdbc.queryForObject("SELECT COALESCE(SUM(cost_amount),0) FROM inv_transaction"
                + " WHERE trans_type IN ('COST_ADJ','COST_REALIZED') AND biz_id ="
                + " (SELECT id FROM inv_transaction WHERE biz_no = 'WO-CR-009B' AND trans_type = 'MES_IN')",
                BigDecimal.class);
        BigDecimal voucherNet = jdbc.queryForObject("SELECT COALESCE(SUM(credit_amount - debit_amount),0)"
                + " FROM fin_voucher_line WHERE subject_code = '5002' AND voucher_id IN"
                + " (SELECT id FROM fin_voucher WHERE biz_type = 'COST_ADJUST' AND biz_no LIKE 'CA%')",
                BigDecimal.class);
        assertAmount("40", expected, "单据应记：在库 30 + 已销 10");
        assertAmount("40", flowSum, "流水两侧相加必须等于单据应记（漏一笔就是真机 −18.5461 那类缺口）");
        assertAmount("40", voucherNet, "凭证 5002 净贷 40（这个口径本来就是对的，改的只是流水侧）");
    }

    @Test
    @DisplayName("9c. M130：全部在库（realizedQty = 0）只写 COST_ADJ，不落 0 金额的 COST_REALIZED")
    void fullyInStockWritesOnlyCostAdj() {
        inbound("CR-IN-9C", "4", "10", null, "WO-CR-009C");
        adjust("WO-CR-009C", "80");

        List<Map<String, Object>> flows = adjustFlows(MATERIAL);
        assertEquals(1, flows.size(), "没有已销部分就不该有 COST_REALIZED：" + flows);
        assertEquals("COST_ADJ", flows.get(0).get("trans_type"));
        assertAmount("40", (BigDecimal) flows.get(0).get("cost_amount"), "4/4 × 40");
    }

    @Test
    @DisplayName("9d. M130：部分出库单连续两次重估不双算（生效差额单一来源：流水）")
    void repeatedRevalueOnPartialDocCountsOnce() {
        inbound("CR-IN-9D", "4", "10", null, "WO-CR-009D");
        outbound("CR-OUT-9D", "1", null);
        adjust("WO-CR-009D", "80");    // +40
        adjust("WO-CR-009D", "100");   // 当前生效 80 → 再 +20

        BigDecimal diffSum = jdbc.queryForObject("SELECT COALESCE(SUM(diff_amount),0) FROM inv_cost_adjust"
                + " WHERE work_order_no = 'WO-CR-009D'", BigDecimal.class);
        BigDecimal realizedSum = jdbc.queryForObject("SELECT COALESCE(SUM(realized_diff_amount),0)"
                + " FROM inv_cost_adjust WHERE work_order_no = 'WO-CR-009D'", BigDecimal.class);
        assertAmount("45", diffSum, "两次在库差额 30 + 15");
        assertAmount("15", realizedSum, "两次已实现差额 10 + 5");
        assertEquals(0, new BigDecimal("60").compareTo(diffSum.add(realizedSum)),
                "累计生效差额必须正好是 100 − 40 = 60；多算一次 realized 就会变成 75（补丁与流水并存的双算）");
        assertAmount("75", stockAmount(MATERIAL), "在手 3 件 × 新价 25 = 75");
    }

    @Test
    @DisplayName("10. 同工单两批：发完的那批落 COST_REALIZED、在手的落 COST_ADJ，5002 合计 = 两次差额")
    void twoBatchesSplitTypes() {
        inbound("CR-IN-10a", "2", "10", "B10A", "WO-CR-0010");
        inbound("CR-IN-10b", "2", "10", "B10B", "WO-CR-0010");
        outbound("CR-OUT-10a", "2", "B10A");
        adjust("WO-CR-0010", "80");   // 当前 40，差 +40，两批各摊 20

        Map<String, BigDecimal> amounts = adjustFlows(MATERIAL).stream().collect(Collectors.toMap(
                f -> (String) f.get("trans_type"), f -> nz((BigDecimal) f.get("cost_amount"))));
        assertAmount("20", amounts.get("COST_REALIZED"), "已发完那批 20");
        assertAmount("20", amounts.get("COST_ADJ"), "在手那批 20");
        assertAmount("-40", subjectBalance("5002", true), "两类凭证都贷 5002，合计 40（借−贷 = −40）");
    }

    @Test
    @DisplayName("11. 月结报表的重估取数认两类：只有 COST_REALIZED 时也取得到")
    void receiptRevaluationCountsRealizedType() {
        inbound("CR-IN-11", "2", "10", null, "WO-CR-0011");
        outbound("CR-OUT-11", "2", null);
        adjust("WO-CR-0011", "30");

        ProductionCostSummaryMapper.SumRow row = receiptMapper.selectReceiptRevaluation(
                LocalDate.now().atStartOfDay(), LocalDate.now().plusDays(1).atStartOfDay());
        assertEquals(1L, row.getCnt(), "只认 COST_ADJ 的话这里是 0");
        assertAmount("10", row.getAmount());
    }

    // ---------------------------------------------------------------- 三副本守卫

    @Test
    @DisplayName("12. M88 台账核对：只有「只进损益」流水时不报差（回放口径也是 0）")
    void ledgerReconcileSeesNoAmountDiff() {
        inbound("CR-IN-12", "2", "10", null, "WO-CR-0012");
        outbound("CR-OUT-12", "2", null);
        adjust("WO-CR-0012", "30");

        LedgerReconcileView view = ledgerReconcileService.preview();
        assertAmount("0", view.getDiffStockReplay(),
                "回放把 COST_REALIZED 当存货增加，就会凭空多 10（真机 752.1369 的来源）");
        List<LedgerReconcileLineView> mine = view.getLines().stream()
                .filter(l -> MATERIAL.equals(l.getMaterialId()))
                .toList();
        assertTrue(mine.isEmpty(), "这个物料不该有任何差异行：" + mine);
    }

    @Test
    @DisplayName("13. 三份 SIGNED_AMOUNT 副本口径一致：估值 / 回放 / 跌价准备都不含这笔")
    void threeSignedAmountCopiesIgnoreRealized() {
        // 在库 40 + 发完批 20 重估 +10
        inbound("CR-IN-13", "4", "10", null, "WO-CR-0013");
        inbound("CR-IN-13b", "2", "10", "B13", "WO-CR-0013b");
        outbound("CR-OUT-13", "2", "B13");
        adjust("WO-CR-0013b", "30");

        assertAmount("40", valuationTotal(MATERIAL), "① 估值表：只有留在库的 40");

        LedgerReconcileView view = ledgerReconcileService.preview();
        assertAmount("0", view.getDiffStockReplay(), "② M88 回放：与台账一致，不报差");

        BigDecimal impairmentCost = impairmentMapper.selectMaterialStock(
                        LocalDateTime.now(), LocalDate.now().minusMonths(12), LocalDate.now())
                .stream()
                .filter(r -> MATERIAL.equals(r.getMaterialId()))
                .map(ImpairmentMapper.MaterialStockRow::getCostAmount)
                .findFirst()
                .orElse(null);
        assertNotNull(impairmentCost, "跌价准备取数里应该有这个物料（它在库 4 件）");
        assertAmount("40", impairmentCost, "③ 跌价准备：成本口径同样是 40，不含那 10");
    }

    // ---------------------------------------------------------------- 辅助

    private void inbound(String idemKey, String qty, String price, String batchNo, String workOrderNo) {
        StockWriteRequest req = new StockWriteRequest();
        req.setIdempotencyKey(idemKey);
        req.setMaterialId(MATERIAL);
        req.setWarehouseId(WAREHOUSE);
        req.setBatchNo(batchNo);
        req.setQuantity(new BigDecimal(qty));
        req.setPrice(new BigDecimal(price));
        req.setExternalNo(workOrderNo);
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND, req, "h-" + idemKey);
    }

    private void outbound(String idemKey, String qty, String batchNo) {
        StockWriteRequest req = new StockWriteRequest();
        req.setIdempotencyKey(idemKey);
        req.setMaterialId(MATERIAL);
        req.setWarehouseId(WAREHOUSE);
        req.setBatchNo(batchNo);
        req.setQuantity(new BigDecimal(qty));
        req.setExternalNo("SO-" + idemKey);
        writeService.write(APP_KEY, OpenApiWriteService.API_OUTBOUND, req, "h-" + idemKey);
    }

    private void adjust(String workOrderNo, String target) {
        costAdjustService.adjustByWorkOrder(workOrderNo, new BigDecimal(target));
    }

    /** 该物料的成本重估流水，按 id 升序 */
    private List<Map<String, Object>> adjustFlows(Long materialId) {
        return jdbc.queryForList("SELECT trans_type, quantity, cost_amount, biz_no, biz_id"
                + " FROM inv_transaction WHERE material_id = ? AND deleted = FALSE"
                + " AND trans_type IN ('COST_ADJ', 'COST_REALIZED') ORDER BY id", materialId);
    }

    private TransScopeRow rowOf(TransScopeResponse resp, String type) {
        return resp.getRows().stream()
                .filter(r -> type.equals(r.getTransType()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("自检结果里没有类型 " + type));
    }

    private BigDecimal valuationTotal(Long materialId) {
        return nz(inventoryCostService.valuation(null, null, materialId).getTotalAmount());
    }

    private BigDecimal closingAmount(Long materialId) {
        return nz(inventoryCostService.costLedger(materialId, null, null, null, null).getClosingAmount());
    }

    private BigDecimal stockAmount(Long materialId) {
        return nz(jdbc.queryForObject("SELECT COALESCE(SUM(round(quantity * cost_price, 4)), 0)"
                + " FROM inv_stock WHERE material_id = ?", BigDecimal.class, materialId));
    }

    /** 某科目累计余额（借 − 贷，POSTED） */
    private BigDecimal subjectBalance(String code, boolean excludeClosing) {
        return nz(jdbc.queryForObject("SELECT COALESCE(SUM(COALESCE(l.debit_amount,0) - COALESCE(l.credit_amount,0)),0)"
                + " FROM fin_voucher_line l JOIN fin_voucher v ON v.id = l.voucher_id"
                + " WHERE v.status = 'POSTED' AND l.subject_code = ?"
                + (excludeClosing ? " AND COALESCE(v.biz_type,'') <> 'PERIOD_CLOSING'" : ""),
                BigDecimal.class, code));
    }

    private void assertAmount(String expected, BigDecimal actual) {
        assertAmount(expected, actual, null);
    }

    private void assertAmount(String expected, BigDecimal actual, String message) {
        assertNotNull(actual, message);
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                (message == null ? "" : message + "：") + "期望 " + expected + "，实际 " + actual);
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private void material(Long id, String code, String name) {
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
        BaseWarehouse w = new BaseWarehouse();
        w.setId(id);
        w.setCode(code);
        w.setName(name);
        w.setStatus("ENABLED");
        w.setDeleted(false);
        warehouseMapper.insert(w);
    }
}
