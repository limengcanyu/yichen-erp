package com.yichen;

import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.dto.CostVarianceBalanceBreakdownView;
import com.yichen.inventory.dto.CostVarianceBalanceItemView;
import com.yichen.inventory.dto.CostVarianceCloseView;
import com.yichen.inventory.service.CostVarianceCloseService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 5002 差异结转口径闸门（M127 建，M128 按可修性分级）。
 *
 * <p>守的是三条：
 * <ol>
 *   <li>分解硬等式 {@code ideal + Σitems + unexplained == balance}——任何一块漏算都会让「干净」判断失真；</li>
 *   <li>凭证与流水不一致（{@code FIXABLE}）时结转必须被拒——真机 2026-12 的 −195.5087 里含
 *       −835.3377 这种钱，直接结转会把存货做小；</li>
 *   <li><b>只有工费摆放差（{@code ABSORBED}）时结转必须放行</b>——M86 §1.3 已证工费在 5001/5002
 *       之间怎么摆都改不了存货合计，摊掉它正是 M87 的本意。M127 把它也拦了，等于让任何做过
 *       分项订正的账套永久无法月结（M128 用例 4/5 就是这条的守卫）。</li>
 * </ol>
 *
 * <p>造数一律 jdbc 直写：闸门要能识别「凭证有、流水没有」（真机 {@code CA20261218-006}）与
 * 「分项有、凭证整额冲 5001」（M125 回填形态）这类脏形态，走服务层造不出来。
 */
class VarianceCloseGateTest extends PostgresIntegrationTest {

    private static final Long MATERIAL = 881001L;
    private static final Long WAREHOUSE = 881002L;
    private static final String PERIOD = YearMonth.now().toString();

    @Autowired private CostVarianceCloseService closeService;

    private final AtomicLong seq = new AtomicLong(930000L);

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        material(MATERIAL, "VG-TEST-MAT", "结转闸门测试成品");
        warehouse(WAREHOUSE, "VG-TEST-WH", "结转闸门测试仓");
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- 干净

    @Test
    @DisplayName("1. 空账：两项全 0、理想余额 0、判为干净，分解硬等式成立")
    void emptyBooksAreClean() {
        CostVarianceBalanceBreakdownView b = preview().getBalanceBreakdown();

        assertNotNull(b, "试算必须带分解");
        assertAmount("0", b.getBalance());
        assertAmount("0", b.getIdealBalance());
        assertAmount("0", b.getContaminatedAmount());
        assertAmount("0", b.getUnexplainedAmount());
        assertAmount("0", b.getBlockingAmount());
        assertAmount("0", b.getAbsorbedAmount());
        assertTrue(b.getClean());
        assertEquals(2, b.getItems().size(), "M128 起只剩两项：账错 / 口径差（原 unsplit 与 fix 已合并）");
        b.getItems().forEach(i -> assertAmount("0", i.getAmount(), i.getLabel()));
        assertIdentity(b);
    }

    @Test
    @DisplayName("2. 分配借 100 + 完工带分项且凭证已拆行：理想 60、无污染、判为干净")
    void splitReceiptWithAllocationIsClean() {
        overheadAllocation("100");
        receipt("WO-VG-0002", "100", LocalDateTime.now().minusHours(2), "60", "30", "10");
        // 记账时 materialCost 有效 → 凭证按分项拆行：5001 拿材料 60、5002 拿工费 40
        voucher("PROD_RECEIPT", "WO-VG-0002", "1405:D:100", "5001:C:60", "5002:C:40");

        CostVarianceBalanceBreakdownView b = preview().getBalanceBreakdown();

        assertAmount("60", b.getBalance(), "账面 = 100 分配 − 40 完工拆行");
        assertAmount("60", b.getIdealBalance(), "理想 = 100 分配 − 0 重估 − 40 工费段");
        assertAmount("0", b.getContaminatedAmount());
        assertAmount("0", b.getUnexplainedAmount());
        assertAmount("0", b.getBlockingAmount());
        assertTrue(b.getClean(), "两项全 0 → 干净");
        assertIdentity(b);
    }

    // ---------------------------------------------------------------- 账错（FIXABLE）

    @Test
    @DisplayName("3. 重估凭证比流水多记 30：gap=−30、判为不干净，结转被拒绝并点名这一块")
    void revaluationVoucherGapBlocksClose() {
        overheadAllocation("100");
        receipt("WO-VG-0003", "100", LocalDateTime.now().minusHours(2), "60", "30", "10");
        voucher("PROD_RECEIPT", "WO-VG-0003", "1405:D:100", "5001:C:60", "5002:C:40");
        // 流水侧一笔重估都没有；凭证侧却记了 30 的贷方 5002（真机 CA20261218-006 的形态）
        voucher("COST_ADJUST", "CA-VG-0003", "1405:D:30", "5002:C:30");

        CostVarianceBalanceBreakdownView b = preview().getBalanceBreakdown();

        assertAmount("30", b.getBalance(), "账面 = 100 分配 − 40 完工 − 30 重估凭证");
        assertAmount("60", b.getIdealBalance(), "理想 = 100 − 0 重估流水 − 40 工费段");
        assertAmount("-30", item(b, CostVarianceBalanceItemView.REVALUATION_VOUCHER_GAP).getAmount());
        assertEquals(CostVarianceBalanceItemView.SEVERITY_FIXABLE,
                item(b, CostVarianceBalanceItemView.REVALUATION_VOUCHER_GAP).getSeverity(),
                "凭证多记属账错，必须能修");
        assertAmount("0", item(b, CostVarianceBalanceItemView.SPLIT_ESTIMATE_DIFF).getAmount(),
                "完工该拆的都拆了，口径差为 0");
        assertAmount("-30", b.getContaminatedAmount(), "余额比理想多 30 贷方");
        assertAmount("30", b.getBlockingAmount(), "需先修账的金额只有 gap 这一笔");
        assertFalse(b.getClean());
        assertIdentity(b);

        BusinessException e = assertThrows(BusinessException.class,
                () -> closeService.close(PERIOD, false, null));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("重估凭证比流水多记"), e.getMessage());
        assertTrue(e.getMessage().contains("30"), e.getMessage());
    }

    // ---------------------------------------------------------------- 口径差（ABSORBED）——M128 语义翻转

    @Test
    @DisplayName("4. 完工分项有、凭证整额冲 5001：coverageGap=40 但判为干净，结转必须放行")
    void unsplitReceiptIsAbsorbedNotBlocking() {
        overheadAllocation("100");
        receipt("WO-VG-0004", "100", LocalDateTime.now().minusHours(2), "60", "30", "10");
        // M125 回填形态：入库时没带分项，凭证整额冲了 5001，5002 一分未贷
        voucher("PROD_RECEIPT", "WO-VG-0004", "1405:D:100", "5001:C:100");

        CostVarianceBalanceBreakdownView b = preview().getBalanceBreakdown();

        assertAmount("100", b.getBalance(), "账面没收过 5002");
        assertAmount("60", b.getIdealBalance(), "理想只该留 60");
        assertAmount("40", item(b, CostVarianceBalanceItemView.SPLIT_ESTIMATE_DIFF).getAmount(),
                "该贷 5002 的工费 40 一分没贷");
        assertEquals(CostVarianceBalanceItemView.SEVERITY_ABSORBED,
                item(b, CostVarianceBalanceItemView.SPLIT_ESTIMATE_DIFF).getSeverity(),
                "工费摆放差只影响科目分布，不构成存货被错记 → 不该拦");
        assertAmount("0", b.getBlockingAmount(), "没有账错，需先修的金额为 0");
        assertAmount("40", b.getAbsorbedAmount(), "结转会一并摊掉的量");
        assertTrue(b.getClean(), "只有工费摆放差 → 干净，可以结");
        assertIdentity(b);

        // M128 语义翻转：这里必须能结，不是抛 30002
        CostVarianceCloseView view = closeService.close(PERIOD, false, null);
        assertEquals("APPLIED", view.getStatus());
        assertFalse(view.getForced(), "不需要强制——它本来就该结");
        assertAmount("0", closeService.preview(PERIOD).getBalanceBreakdown().getBalance(),
                "结完 5002 归零");
    }

    @Test
    @DisplayName("5. 完工分项 40 只补订正 30：coverageGap=+10（还该贷 10），仍判为干净")
    void partialSplitFixStillClosable() {
        overheadAllocation("100");
        receipt("WO-VG-0005", "100", LocalDateTime.now().minusHours(2), "60", "30", "10");
        voucher("PROD_RECEIPT", "WO-VG-0005", "1405:D:100", "5001:C:100");
        // 订正只补了 30（真机 PROD_SPLIT_FIX 贷 5002 1081.5604 是「按全量估算」的粗订正）
        voucher("PROD_SPLIT_FIX", "PS-VG-0005", "5001:D:30", "5002:C:30");

        CostVarianceBalanceBreakdownView b = preview().getBalanceBreakdown();

        assertAmount("70", b.getBalance(), "账面 = 100 分配 − 30 订正");
        assertAmount("10", item(b, CostVarianceBalanceItemView.SPLIT_ESTIMATE_DIFF).getAmount(),
                "该贷 40、已贷 30 → 还该贷 10");
        assertAmount("0", b.getBlockingAmount());
        assertTrue(b.getClean());
        assertIdentity(b);
    }

    @Test
    @DisplayName("6. 完工分项 40、订正补了 50（超覆盖 10）：coverageGap=−10，仍判为干净")
    void overSplitFixStillClosable() {
        overheadAllocation("100");
        receipt("WO-VG-0006", "100", LocalDateTime.now().minusHours(2), "60", "30", "10");
        voucher("PROD_RECEIPT", "WO-VG-0006", "1405:D:100", "5001:C:100");
        // 真机形态：订正按「完工总额 − 领料额」全量估算，可能比「按分项能核实」的多
        voucher("PROD_SPLIT_FIX", "PS-VG-0006", "5001:D:50", "5002:C:50");

        CostVarianceBalanceBreakdownView b = preview().getBalanceBreakdown();

        assertAmount("50", b.getBalance(), "账面 = 100 分配 − 50 订正");
        assertAmount("60", b.getIdealBalance(), "理想 = 100 − 40 工费段");
        assertAmount("-10", item(b, CostVarianceBalanceItemView.SPLIT_ESTIMATE_DIFF).getAmount(),
                "该贷 40、实贷 50 → 超覆盖 10");
        assertEquals("MINUS", item(b, CostVarianceBalanceItemView.SPLIT_ESTIMATE_DIFF).getSign());
        assertAmount("0", b.getBlockingAmount());
        assertTrue(b.getClean(), "符号相反也同样放行——方向不是判据，可修性才是");
        assertIdentity(b);
    }

    // ---------------------------------------------------------------- 残差

    @Test
    @DisplayName("7. 5002 上出现本口径未覆盖的业务类型：残差单列且拦结转，不许倒挤成某一项")
    void unexplainedBusinessTypeIsReportedSeparately() {
        overheadAllocation("100");
        voucher("MANUAL_JE", "MJ-VG-0007", "5001:D:10", "5002:C:10");

        CostVarianceBalanceBreakdownView b = preview().getBalanceBreakdown();

        assertAmount("90", b.getBalance());
        assertAmount("100", b.getIdealBalance(), "理想里只有分配那 100");
        assertAmount("-10", b.getContaminatedAmount());
        assertAmount("-10", b.getUnexplainedAmount(), "两项都归 0，差额必须是残差而不是被摊进某一项");
        assertAmount("10", b.getBlockingAmount(), "残差也是账错，必须拦");
        assertFalse(b.getClean());
        assertIdentity(b);

        BusinessException e = assertThrows(BusinessException.class,
                () -> closeService.close(PERIOD, false, null));
        assertTrue(e.getMessage().contains("无法归因"), e.getMessage());
    }

    // ---------------------------------------------------------------- 强制放行

    @Test
    @DisplayName("8. 强制结转：force=true 放行并落 forced + 原因，未填原因时兜默认文案")
    void forceClosesAndLeavesTrace() {
        overheadAllocation("100");
        receipt("WO-VG-0008", "100", LocalDateTime.now().minusHours(2), "60", "30", "10");
        voucher("PROD_RECEIPT", "WO-VG-0008", "1405:D:100", "5001:C:60", "5002:C:40");
        voucher("COST_ADJUST", "CA-VG-0008", "1405:D:30", "5002:C:30");

        CostVarianceCloseView view = closeService.close(PERIOD, true, null);

        assertEquals("APPLIED", view.getStatus());
        assertTrue(view.getForced(), "返回体要能直接看出「这张单是被强制的」");
        assertNotNull(view.getForceReason());
        Boolean forced = jdbc.queryForObject(
                "SELECT forced FROM inv_cost_variance_close WHERE doc_no = ?", Boolean.class, view.getDocNo());
        String reason = jdbc.queryForObject(
                "SELECT force_reason FROM inv_cost_variance_close WHERE doc_no = ?", String.class, view.getDocNo());
        assertTrue(Boolean.TRUE.equals(forced), "forced 必须落库");
        assertNotNull(reason);
        assertTrue(reason.contains("未填写原因"), reason);

        // 反做后重结：这次填原因
        closeService.rollback(PERIOD);
        CostVarianceCloseView again = closeService.close(PERIOD, true, "账已核实：重估凭证差额按 M126 结论保留");
        assertEquals("账已核实：重估凭证差额按 M126 结论保留", again.getForceReason());
    }

    // ---------------------------------------------------------------- 造数

    /** 制造费用分配：借 5002 / 贷 5001（真机 8000/1 张就是这个形态） */
    private void overheadAllocation(String amount) {
        voucher("OVERHEAD_ALLOC", "OA-" + seq.get(), "5002:D:" + amount, "5001:C:" + amount);
    }

    /** 完工入库流水：三列分项传 null 即「未拆」形态 */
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

    /** 成本重估流水：{@code biz_id} 指向被重估的完工入库流水，金额可 0（只造配对、不改成本） */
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
     * <p>{@code biz_id} 用凭证自己的 id：既避开 {@code uk_fin_voucher_biz}，也让「同一业务类型两张凭证」
     * （N4 的补记场景）造得出来。
     */
    private void voucher(String bizType, String bizNo, String... legs) {
        long id = seq.incrementAndGet();
        String docNo = "PZ-VG-" + id;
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
                id, docNo, LocalDate.now(), bizType, id, bizNo, debit, credit);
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

    private CostVarianceCloseView preview() {
        return closeService.preview(PERIOD);
    }

    private static CostVarianceBalanceItemView item(CostVarianceBalanceBreakdownView b, String code) {
        return b.getItems().stream()
                .filter(i -> code.equals(i.getCode()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("分解里没有 " + code));
    }

    /**
     * 硬等式：{@code ideal + Σitems + unexplained == balance}。
     *
     * <p>残差必须参与等式——它存在的意义就是「剩下的没归因到」，把它排除在外就等于假设
     * 「5002 上只会有这几类凭证」，那个假设一旦不成立，等式就会静默失真（M126 residual 同款）。
     */
    private static void assertIdentity(CostVarianceBalanceBreakdownView b) {
        BigDecimal sum = b.getItems().stream()
                .map(CostVarianceBalanceItemView::getAmount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        assertEquals(0, b.getIdealBalance().add(sum).add(b.getUnexplainedAmount()).compareTo(b.getBalance()),
                "ideal + Σitems + unexplained 必须等于 balance：ideal " + b.getIdealBalance() + " + Σ" + sum
                        + " + 残差 " + b.getUnexplainedAmount() + " ≠ balance " + b.getBalance());
        assertEquals(0, b.getBalance().subtract(b.getIdealBalance()).compareTo(b.getContaminatedAmount()),
                "contaminated 必须等于 balance − ideal");
        assertEquals(0, sum.add(b.getUnexplainedAmount()).compareTo(b.getContaminatedAmount()),
                "Σitems + unexplained 必须等于 contaminated");
        // blocking 只累加 FIXABLE 项与残差；absorbed 只累加 ABSORBED 项
        BigDecimal fixable = b.getItems().stream()
                .filter(i -> CostVarianceBalanceItemView.SEVERITY_FIXABLE.equals(i.getSeverity()))
                .map(i -> i.getAmount().abs())
                .reduce(b.getUnexplainedAmount().abs(), BigDecimal::add);
        BigDecimal absorbed = b.getItems().stream()
                .filter(i -> CostVarianceBalanceItemView.SEVERITY_ABSORBED.equals(i.getSeverity()))
                .map(CostVarianceBalanceItemView::getAmount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        assertEquals(0, fixable.compareTo(b.getBlockingAmount()), "blockingAmount 必须是 FIXABLE + 残差");
        assertEquals(0, absorbed.compareTo(b.getAbsorbedAmount()), "absorbedAmount 必须是 ABSORBED 之和");
        assertEquals(0, b.getItems().stream()
                        .filter(i -> i.getSeverity() == null || i.getSeverity().isBlank())
                        .count(),
                "每一项都必须标 severity，否则前端不知道该不该显示「需要先修」");
    }

    private static String subjectName(String code) {
        return switch (code) {
            case "5001" -> "生产成本";
            case "5002" -> "生产成本差异";
            case "1405" -> "库存商品";
            default -> code;
        };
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
