package com.yichen;

import com.yichen.framework.config.TenantContext;
import com.yichen.report.dto.ProductionCostAccountView;
import com.yichen.report.dto.ProductionCostRevaluationBreakdownView;
import com.yichen.report.dto.ProductionCostSummaryView;
import com.yichen.report.dto.ProductionCostWipDiffBreakdownView;
import com.yichen.report.service.ProductionCostSummaryService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 在制差异分层归因（M126，设计见 {@code docs/wip-diff-attribution-design.md} §6）。
 *
 * <p>问题背景：M76 的 {@code wipDiff = −827.9377} 一直是个说不清的净额。M125 的重估只是把它在
 * 5001 / 5002 之间搬动（5001 −571→−814、5002 −257→−13），合计一分没动。本类守的是「三层拆开后
 * {@code explained} 必须恒等于 {@code wipDiff}、{@code residual} 为 0」——
 * 漏一类不会让页面报错，只会让勾稽关系静默失效。
 *
 * <p>造数一律按真机形态：{@code MES_OUT} 数量为负、金额为正（真机 62 笔 −441 / 5264.0335），
 * 与 {@code ProductionCostSummaryTest} 用相反符号造的用例互不干扰（每个用例清表）。
 */
class WipDiffAttributionTest extends PostgresIntegrationTest {

    private static final Long MATERIAL = 880901L;
    private static final Long WAREHOUSE = 880902L;
    private static final String PERIOD = "2026-12";
    private static final LocalDate DAY = LocalDate.of(2026, 12, 15);

    @Autowired private ProductionCostSummaryService summaryService;

    private final AtomicLong seq = new AtomicLong(920000L);

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        material(MATERIAL, "WD-TEST-MAT", "在制差异分层测试成品");
        warehouse(WAREHOUSE, "WD-TEST-WH", "在制差异分层测试仓");
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- 分层本体

    @Test
    @DisplayName("1. 空库：三块全 0、explained 与 wipDiff 同为 0、residual 为 0")
    void emptyPeriodHasZeroBreakdown() {
        ProductionCostSummaryView view = summaryService.summary(PERIOD);

        assertAmount("0", view.getWipDiff());
        breakdown(view).getClass();
        assertAmount("0", breakdown(view).getRevaluationVoucherGap());
        assertAmount("0", breakdown(view).getSubjectLegacyAmount());
        assertAmount("0", breakdown(view).getReceiptSplitMirror());
        assertAmount("0", breakdown(view).getExplained());
        assertAmount("0", breakdown(view).getResidual());
        assertAmount("0", view.getRevaluationBreakdown().getUnpairedFlowAmount());
        assertAmount("0", view.getRevaluationBreakdown().getUnpairedVoucherAmount());
    }

    @Test
    @DisplayName("2. 完工带分项且凭证已拆行：镜像 0，两行与合计全为 0")
    void splitReceiptLeavesNoMirror() {
        LocalDateTime t1 = DAY.atTime(9, 0);
        long inbound = receipt("WO-WD-0002", "100", t1, "60", "30", "10");
        assertTrue(inbound > 0);
        issue("MI-WD-0002", "60", t1.minusHours(1));

        voucher("PROD_ISSUE", "MI-WD-0002", DAY, "5001:D:60", "1405:C:60");
        voucher("PROD_RECEIPT", "WO-WD-0002", DAY, "1405:D:100", "5001:C:60", "5002:C:40");

        ProductionCostSummaryView view = summaryService.summary(PERIOD);
        assertAmount("0", breakdown(view).getReceiptSplitMirror(), "凭证已拆行，镜像必须是 0");
        assertAmount("0", account(view, "5001").getDiff());
        assertAmount("0", account(view, "5002").getDiff());
        assertAmount("0", view.getWipDiff());
        assertAmount("0", breakdown(view).getResidual());
    }

    @Test
    @DisplayName("3. 完工带分项但凭证整额贷 5001（M125 回填形态）：镜像 40，两行 diff 仍归零")
    void unsplitReceiptShowsMirrorButNoSubjectDiff() {
        LocalDateTime t1 = DAY.atTime(9, 0);
        receipt("WO-WD-0003", "100", t1, "60", "30", "10");
        issue("MI-WD-0003", "60", t1.minusHours(1));

        voucher("PROD_ISSUE", "MI-WD-0003", DAY, "5001:D:60", "1405:C:60");
        // 记账时 materialCost 还是 null（costPending），凭证整额贷 5001——真机 11 笔就是这个形态
        voucher("PROD_RECEIPT", "WO-WD-0003", DAY, "1405:D:100", "5001:C:100");

        ProductionCostSummaryView view = summaryService.summary(PERIOD);
        assertAmount("40", breakdown(view).getReceiptSplitMirror(), "工费段 100 − 60 = 40 没拆出去");
        assertAmount("40", account(view, "5001").getSplitMirror(), "两行拿到同一个镜像数");
        assertAmount("40", account(view, "5002").getSplitMirror());
        assertAmount("0", account(view, "5001").getDiff(), "镜像已从 should 还原，diff 应归零");
        assertAmount("0", account(view, "5002").getDiff());
        assertAmount("0", view.getWipDiff(), "镜像对合计恒为 0");
        assertAmount("0", breakdown(view).getResidual());
    }

    @Test
    @DisplayName("4. 重估凭证比流水多 100：gap=100、5002 差 −100、explained 等于 wipDiff")
    void voucherOverRecordedRevaluationSurfacesAsGap() {
        LocalDateTime t1 = DAY.atTime(9, 0);
        long inbound = receipt("WO-WD-0004", "100", t1, "60", "30", "10");
        issue("MI-WD-0004", "60", t1.minusHours(1));

        voucher("PROD_ISSUE", "MI-WD-0004", DAY, "5001:D:60", "1405:C:60");
        voucher("PROD_RECEIPT", "WO-WD-0004", DAY, "1405:D:100", "5001:C:100");
        revaluation(inbound, "WO-WD-0004", "100", t1.plusHours(1));
        // 流水只记了 100，凭证却贷了 200 —— 差 100 就是「凭证多记」
        voucher("COST_ADJUST", "CA-WD-0004", DAY, "1405:D:200", "5002:C:200");

        ProductionCostSummaryView view = summaryService.summary(PERIOD);
        assertAmount("100", breakdown(view).getRevaluationVoucherGap());
        assertAmount("0", breakdown(view).getSubjectLegacyAmount());
        assertAmount("-100", account(view, "5002").getDiff());
        assertAmount("-100", view.getWipDiff());
        assertAmount("-100", breakdown(view).getExplained(), "explained 必须恒等于 wipDiff");
        assertAmount("0", breakdown(view).getResidual());
    }

    @Test
    @DisplayName("5. 重估的对方科目记到 5001（旧口径）：legacy=7.4、5001 差 7.4、explained 增加 7.4")
    void legacySubjectOn5001IsAttributed() {
        LocalDateTime t1 = DAY.atTime(9, 0);
        receipt("WO-WD-0005", "100", t1, "60", "30", "10");
        issue("MI-WD-0005", "60", t1.minusHours(1));

        voucher("PROD_ISSUE", "MI-WD-0005", DAY, "5001:D:60", "1405:C:60");
        voucher("PROD_RECEIPT", "WO-WD-0005", DAY, "1405:D:100", "5001:C:100");
        // 没有流水、只有凭证：真机 CA20261218-006 的形态
        voucher("COST_ADJUST", "CA-WD-0005", DAY, "5001:D:7.40", "1405:C:7.40");

        ProductionCostSummaryView view = summaryService.summary(PERIOD);
        assertAmount("7.4", breakdown(view).getSubjectLegacyAmount());
        assertAmount("7.4", account(view, "5001").getDiff());
        assertAmount("0", account(view, "5002").getDiff());
        assertAmount("7.4", view.getWipDiff());
        assertAmount("7.4", breakdown(view).getExplained());
        assertAmount("0", breakdown(view).getResidual());
    }

    @Test
    @DisplayName("6. 双向未配对：流水 70 / 凭证 90 配不上，笔数金额精确、gap 等于两边总量差")
    void unpairedRowsAreListedBothSides() {
        LocalDateTime t1 = DAY.atTime(9, 0);
        long inbound = receipt("WO-WD-0006", "100", t1, null, null, null);
        voucher("PROD_RECEIPT", "WO-WD-0006", DAY, "1405:D:100", "5001:C:100");

        revaluation(inbound, "WO-WD-0006", "50", t1.plusHours(1));
        revaluation(inbound, "WO-WD-0006", "70", t1.plusHours(2));
        voucher("COST_ADJUST", "CA-WD-0006A", DAY, "1405:D:50", "5002:C:50");
        voucher("COST_ADJUST", "CA-WD-0006B", DAY, "1405:D:90", "5002:C:90");

        ProductionCostRevaluationBreakdownView reval = summaryService.summary(PERIOD).getRevaluationBreakdown();
        assertAmount("120", reval.getFlowAmount());
        assertEquals(2, reval.getFlowCount());
        assertAmount("140", reval.getVoucherAmount());
        assertEquals(2, reval.getVoucherCount());
        assertAmount("20", reval.getVoucherFlowGap());
        assertEquals(1, reval.getUnpairedFlowCount(), "50 配掉了，只剩 70：" + reval.getUnpairedFlow());
        assertAmount("70", reval.getUnpairedFlowAmount());
        assertEquals(1, reval.getUnpairedVoucherCount(), "50 配掉了，只剩 90：" + reval.getUnpairedVoucher());
        assertAmount("90", reval.getUnpairedVoucherAmount());
        assertAmount("70", reval.getUnpairedFlow().get(0).getAmount());
        assertAmount("90", reval.getUnpairedVoucher().get(0).getAmount());
        assertEquals(0, reval.getBulkFlowCount(), "两笔不同分钟，不算灌库批次");
    }

    @Test
    @DisplayName("7. 灌库批次识别：同一分钟 20 笔未配对流水全部标 bulk，不靠写死日期")
    void bulkBatchDetectedByMinuteBucket() {
        LocalDateTime base = DAY.atTime(9, 34, 0);
        long inbound = receipt("WO-WD-0007", "100", base, null, null, null);
        voucher("PROD_RECEIPT", "WO-WD-0007", DAY, "1405:D:100", "5001:C:100");

        for (int i = 0; i < 20; i++) {
            revaluation(inbound, "WO-WD-0007", "1", base.plusSeconds(i));
        }

        ProductionCostRevaluationBreakdownView reval = summaryService.summary(PERIOD).getRevaluationBreakdown();
        assertEquals(20, reval.getUnpairedFlowCount());
        assertEquals(20, reval.getBulkFlowCount(), "同一分钟 20 笔 → 全部判为灌库批次");
        assertAmount("20", reval.getUnpairedFlowAmount());
        assertTrue(reval.getUnpairedFlow().stream().allMatch(r -> r.isBulk()));
    }

    // ---------------------------------------------------------------- 造数

    /** 领料：真机形态是数量为负、金额为正（MES_OUT 62 笔 −441 / 5264.0335） */
    private long issue(String bizNo, String amount, LocalDateTime time) {
        BigDecimal value = new BigDecimal(amount);
        long id = seq.incrementAndGet();
        jdbc.update("""
                INSERT INTO inv_transaction (id, tenant_id, material_id, warehouse_id, trans_type,
                    biz_type, biz_id, biz_no, quantity, cost_amount, balance_qty, trans_time, deleted)
                VALUES (?, 1, ?, ?, 'MES_OUT', 'MES_ISSUE', ?, ?, ?, ?, 0, ?, FALSE)
                """, id, MATERIAL, WAREHOUSE, id, bizNo, value.negate(), value, time);
        return id;
    }

    /** 完工入库：三列分项传 null 即「未拆」形态（与 M125 的 unsplit 判据一致） */
    private long receipt(String bizNo, String amount, LocalDateTime time,
                         String materialCost, String laborCost, String overheadCost) {
        BigDecimal value = new BigDecimal(amount);
        long id = seq.incrementAndGet();
        jdbc.update("""
                INSERT INTO inv_transaction (id, tenant_id, material_id, warehouse_id, trans_type,
                    biz_type, biz_id, biz_no, quantity, cost_amount, balance_qty, trans_time,
                    material_cost_amount, labor_cost_amount, overhead_cost_amount, deleted)
                VALUES (?, 1, ?, ?, 'MES_IN', 'MES_WORK_ORDER', ?, ?, 10, ?, 10, ?, ?, ?, ?, FALSE)
                """, id, MATERIAL, WAREHOUSE, id, bizNo, value, time,
                materialCost == null ? null : new BigDecimal(materialCost),
                laborCost == null ? null : new BigDecimal(laborCost),
                overheadCost == null ? null : new BigDecimal(overheadCost));
        return id;
    }

    /** 成本重估流水：{@code biz_id} 指向被重估的完工流水——只有挂在完工上的才进 5002 */
    private void revaluation(long targetTxId, String bizNo, String amount, LocalDateTime time) {
        jdbc.update("""
                INSERT INTO inv_transaction (id, tenant_id, material_id, warehouse_id, trans_type,
                    biz_type, biz_id, biz_no, quantity, cost_amount, balance_qty, trans_time, deleted)
                VALUES (?, 1, ?, ?, 'COST_ADJ', 'MES_WORK_ORDER', ?, ?, 0, ?, 0, ?, FALSE)
                """, seq.incrementAndGet(), MATERIAL, WAREHOUSE, targetTxId, bizNo,
                new BigDecimal(amount), time);
    }

    /**
     * 造一张 POSTED 凭证。{@code legs} 每项形如 {@code "5001:D:60"}（借）或 {@code "5002:C:40"}（贷）。
     *
     * <p>不用 {@code FinanceService.post} 是为了能造出「凭证有、流水没有」这种真实存在的脏形态
     * （真机 CA20261218-006），走服务层反而造不出来。
     */
    private long voucher(String bizType, String bizNo, LocalDate date, String... legs) {
        long id = seq.incrementAndGet();
        String docNo = "PZ-WD-" + id;
        BigDecimal debit = BigDecimal.ZERO;
        BigDecimal credit = BigDecimal.ZERO;
        for (String leg : legs) {
            String[] parts = leg.split(":");
            BigDecimal amount = new BigDecimal(parts[2]);
            if ("D".equals(parts[1])) {
                debit = debit.add(amount);
            } else {
                credit = credit.add(amount);
            }
        }
        jdbc.update("INSERT INTO fin_voucher (id, tenant_id, doc_no, voucher_date, biz_type, biz_id, biz_no, "
                        + "total_debit, total_credit, status, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, ?, ?, ?, ?, 'POSTED', FALSE)",
                id, docNo, date, bizType, id, bizNo, debit, credit);
        int lineNo = 0;
        for (String leg : legs) {
            String[] parts = leg.split(":");
            BigDecimal amount = new BigDecimal(parts[2]);
            boolean isDebit = "D".equals(parts[1]);
            jdbc.update("INSERT INTO fin_voucher_line (id, tenant_id, doc_no, voucher_id, line_no, summary, "
                            + "subject_code, subject_name, debit_amount, credit_amount, deleted) "
                            + "VALUES (?, 1, ?, ?, ?, ?, ?, ?, ?, ?, FALSE)",
                    seq.incrementAndGet(), docNo, id, ++lineNo, bizType + "-" + bizNo,
                    parts[0], subjectName(parts[0]),
                    isDebit ? amount : BigDecimal.ZERO,
                    isDebit ? BigDecimal.ZERO : amount);
        }
        return id;
    }

    private static String subjectName(String code) {
        return switch (code) {
            case "5001" -> "生产成本";
            case "5002" -> "生产成本差异";
            case "1405" -> "库存商品";
            case "6401" -> "主营业务成本";
            default -> code;
        };
    }

    private void material(Long id, String code, String name) {
        jdbc.update("INSERT INTO base_material (id, tenant_id, code, name, unit, status, deleted) "
                + "VALUES (?, 1, ?, ?, 'PCS', 'ENABLED', FALSE)", id, code, name);
    }

    private void warehouse(Long id, String code, String name) {
        jdbc.update("INSERT INTO base_warehouse (id, tenant_id, code, name, status, deleted) "
                + "VALUES (?, 1, ?, ?, 'ENABLED', FALSE)", id, code, name);
    }

    // ---------------------------------------------------------------- 断言辅助

    private static ProductionCostWipDiffBreakdownView breakdown(ProductionCostSummaryView view) {
        return view.getWipDiffBreakdown();
    }

    private static ProductionCostAccountView account(ProductionCostSummaryView view, String code) {
        return view.getAccounts().stream()
                .filter(a -> code.equals(a.getSubjectCode()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("没有科目 " + code));
    }

    private static void assertAmount(String expected, BigDecimal actual) {
        assertAmount(expected, actual, null);
    }

    private static void assertAmount(String expected, BigDecimal actual, String message) {
        assertNotNull(actual, message);
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                (message == null ? "" : message + "：") + "期望 " + expected + "，实际 " + actual);
    }
}
