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
 * 5002 差异结转口径闸门（M127，设计见 {@code docs/variance-close-gate-design.md} §6）。
 *
 * <p>守的是两条：① 分解硬等式 {@code ideal + Σitems == balance}，任何一块漏算都会让「干净」判断失真；
 * ② 余额含非差异时结转必须被拒（真机 2026-12 的 −195.5087 里含 −1,095.1853 非差异，
 * 直接结转会把这笔钱摊进存货与销售成本，方向还与「该摊进成本」相反）。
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
    @DisplayName("1. 空账：三块全 0、理想余额 0、判为干净，分解硬等式成立")
    void emptyBooksAreClean() {
        CostVarianceBalanceBreakdownView b = preview().getBalanceBreakdown();

        assertNotNull(b, "试算必须带分解");
        assertAmount("0", b.getBalance());
        assertAmount("0", b.getIdealBalance());
        assertAmount("0", b.getContaminatedAmount());
        assertAmount("0", b.getUnexplainedAmount());
        assertTrue(b.getClean());
        assertEquals(3, b.getItems().size());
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
        assertTrue(b.getClean(), "三块全 0 → 干净");
        assertIdentity(b);
    }

    // ---------------------------------------------------------------- 三块成因

    @Test
    @DisplayName("3. 重估凭证比流水多记 30：gap=30、余额比理想更贷，结转被拒绝并点名这一块")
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
        assertAmount("0", item(b, CostVarianceBalanceItemView.RECEIPT_SPLIT_UNSPLIT).getAmount());
        assertAmount("-30", b.getContaminatedAmount(), "余额比理想多 30 贷方");
        assertFalse(b.getClean());
        assertIdentity(b);

        BusinessException e = assertThrows(BusinessException.class,
                () -> closeService.close(PERIOD, false, null));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("重估凭证多记"), e.getMessage());
        assertTrue(e.getMessage().contains("30"), e.getMessage());
    }

    @Test
    @DisplayName("4. 完工分项有、凭证整额冲 5001：unsplit=40，补一张拆行凭证后恢复干净")
    void unsplitReceiptBlocksUntilCredited() {
        overheadAllocation("100");
        receipt("WO-VG-0004", "100", LocalDateTime.now().minusHours(2), "60", "30", "10");
        voucher("PROD_RECEIPT", "WO-VG-0004", "1405:D:100", "5001:C:100");

        CostVarianceBalanceBreakdownView before = preview().getBalanceBreakdown();
        assertAmount("100", before.getBalance(), "账面没收过 5002");
        assertAmount("60", before.getIdealBalance(), "理想只该留 60");
        assertAmount("40", item(before, CostVarianceBalanceItemView.RECEIPT_SPLIT_UNSPLIT).getAmount());
        assertFalse(before.getClean());
        assertIdentity(before);

        // 补一张「该拆的那部分」凭证（真机修复方式：补分项后重估，重估凭证贷 5002 40）
        voucher("PROD_RECEIPT", "WO-VG-0004B", "1405:D:40", "5002:C:40");

        CostVarianceBalanceBreakdownView after = preview().getBalanceBreakdown();
        assertAmount("60", after.getBalance());
        assertAmount("0", item(after, CostVarianceBalanceItemView.RECEIPT_SPLIT_UNSPLIT).getAmount());
        assertTrue(after.getClean(), "补记后应恢复干净");
        assertIdentity(after);
    }

    @Test
    @DisplayName("5. 口径订正只调存货与 5001、未动 5002：fix 记成偏移并拦住结转")
    void splitFixShowsAsOffset() {
        overheadAllocation("100");
        receipt("WO-VG-0005", "100", LocalDateTime.now().minusHours(2), "60", "30", "10");
        voucher("PROD_RECEIPT", "WO-VG-0005", "1405:D:100", "5001:C:60", "5002:C:40");
        // M86 口径订正：把完工分项的工费段搬进 5002（真机 PROD_SPLIT_FIX 贷 5002 1081.5604）
        voucher("PROD_SPLIT_FIX", "PS-VG-0005", "1405:D:30", "5002:C:30");

        CostVarianceBalanceBreakdownView b = preview().getBalanceBreakdown();

        assertAmount("30", b.getBalance(), "账面 = 100 − 40 完工 − 30 订正");
        assertAmount("60", b.getIdealBalance(), "理想 = 100 − 0 重估流水 − 40 工费段");
        assertAmount("0", item(b, CostVarianceBalanceItemView.REVALUATION_VOUCHER_GAP).getAmount());
        assertAmount("-30", item(b, CostVarianceBalanceItemView.SPLIT_FIX).getAmount(),
                "订正贷了 5002、理想口径又按分项算一次，同一笔被计两遍，表现为 −30");
        assertFalse(b.getClean());
        assertIdentity(b);
    }

    @Test
    @DisplayName("6. 5002 上出现本口径未覆盖的业务类型：残差单列，不许倒挤成某一项")
    void unexplainedBusinessTypeIsReportedSeparately() {
        overheadAllocation("100");
        voucher("MANUAL_JE", "MJ-VG-0006", "5001:D:10", "5002:C:10");

        CostVarianceBalanceBreakdownView b = preview().getBalanceBreakdown();

        assertAmount("90", b.getBalance());
        assertAmount("100", b.getIdealBalance(), "理想里只有分配那 100");
        assertAmount("-10", b.getContaminatedAmount());
        assertAmount("-10", b.getUnexplainedAmount(), "三块都归 0，差额必须是残差而不是被摊进某一块");
        assertFalse(b.getClean());
        assertIdentity(b);

        BusinessException e = assertThrows(BusinessException.class,
                () -> closeService.close(PERIOD, false, null));
        assertTrue(e.getMessage().contains("无法归因"), e.getMessage());
    }

    // ---------------------------------------------------------------- 强制放行

    @Test
    @DisplayName("7. 强制结转：force=true 放行并落 forced + 原因，未填原因时兜默认文案")
    void forceClosesAndLeavesTrace() {
        overheadAllocation("100");
        receipt("WO-VG-0007", "100", LocalDateTime.now().minusHours(2), "60", "30", "10");
        voucher("PROD_RECEIPT", "WO-VG-0007", "1405:D:100", "5001:C:60", "5002:C:40");
        voucher("COST_ADJUST", "CA-VG-0007", "1405:D:30", "5002:C:30");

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
     * 「5002 上只会有这四类凭证」，那个假设一旦不成立，等式就会静默失真（M126 residual 同款）。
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
