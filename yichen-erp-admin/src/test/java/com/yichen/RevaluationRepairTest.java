package com.yichen;

import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.dto.RevaluationReconcileView;
import com.yichen.inventory.dto.RevaluationRepairResult;
import com.yichen.inventory.service.CostRevaluationReconcileService;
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
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 成本重估两侧对照与补账（M129，见 {@code docs/revaluation-repair-design.md}）。
 *
 * <p>守的是真机查明的三件事，以及它们的反面：
 * <ol>
 *   <li><b>凭证是对的</b>：只要单应记 = 5002 净额就必须判「无缺口」，不能因为总额对不上就去动凭证；</li>
 *   <li><b>缺的流水只在「部分出库」单上</b>：{@code diff=0} 的全出库单已经由 {@code adjustFullyRealized}
 *       写过流水，再补一遍就是双算（真机 33 笔 752.14）；</li>
 *   <li><b>一张单可以同时缺两样</b>：真机 {@code CA20261218-006} 既漏已实现流水、凭证又把对方科目记成 5001，
 *       用「选一个」的判定会漏掉另一类崩溃静默。</li>
 * </ol>
 *
 * <p>造数一律 jdbc 直写：这几类脏形态（有单无流水、有凭证无 5002 行、漏记已实现）走服务层造不出来。
 */
class RevaluationRepairTest extends PostgresIntegrationTest {

    private static final Long MATERIAL = 882001L;
    private static final Long WAREHOUSE = 882002L;
    private static final Long INBOUND = 882003L;
    private static final String PERIOD = YearMonth.now().toString();

    @Autowired private CostRevaluationReconcileService service;

    private final AtomicLong seq = new AtomicLong(940000L);

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        material(MATERIAL, "RR-TEST-MAT", "重估补账测试成品");
        warehouse(WAREHOUSE, "RR-TEST-WH", "重估补账测试仓");
        inboundFlow();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- 对照

    @Test
    @DisplayName("1. 空账：四列全 0、两个残差 0、判为已平、无缺口")
    void emptyBooksAreBalanced() {
        RevaluationReconcileView v = reconcile();

        assertEquals(0, v.getDocCount());
        assertAmount("0", v.getExpectedAmount());
        assertAmount("0", v.getFlowAmount());
        assertAmount("0", v.getVoucherAmount());
        assertAmount("0", v.getFlowResidual());
        assertAmount("0", v.getVoucherResidual());
        assertTrue(v.isIdentityHolds(), "空账必须两侧都平");
        assertFalse(v.isRepairable(), "没有缺口就不该给补账入口");
        assertEquals(0, v.getRows().size());
    }

    @Test
    @DisplayName("2. 部分出库单：流水只有在库差额、已实现 9.5 没落流水 → 判 MISSING_REALIZED_FLOW")
    void partialOutboundDocMissesRealizedFlow() {
        long doc = adjust("CA-RR-0002", "WO-RR-0002", "12.5", "9.5");

        RevaluationReconcileView v = reconcile();

        assertAmount("22", v.getExpectedAmount(), "应记 = 在库 12.5 + 已实现 9.5");
        assertAmount("12.5", v.getFlowAmount(), "流水只有 COST_ADJ 那 12.5");
        assertEquals(1, v.getMissingRealizedFlows().getDocCount());
        assertAmount("9.5", v.getMissingRealizedFlows().getAmount());
        assertTrue(v.getMissingRealizedFlows().getDocNos().contains("CA-RR-0002"));
        assertAmount("0", v.getFlowResidual(), "应记 − 流水 − 漏记流水 == 0");
        assertTrue(v.isIdentityHolds());
        assertTrue(v.isRepairable());
    }

    @Test
    @DisplayName("3. 全出库单（diff=0、已实现 7）：已有 COST_REALIZED 流水 → 不算缺口")
    void fullyRealizedDocIsNotAGap() {
        long doc = adjust("CA-RR-0003", "WO-RR-0003", "0", "7");
        realizedFlow("CA-RR-0003", "7");
        // 单应记 7 的凭证（贷 5002 7）也要造：否则它会被算成「缺凭证」，用例就测不到「不漏补流水」
        voucher("COST_ADJUST", "CA-RR-0003", "6401:D:7", "5002:C:7");

        RevaluationReconcileView v = reconcile();

        assertEquals(0, v.getMissingRealizedFlows().getDocCount(), "diff=0 的单不该进「漏记流水」");
        assertAmount("0", v.getFlowResidual());
        assertTrue(v.isIdentityHolds());
        assertFalse(v.isRepairable(), "没有缺口，不该给补账入口");
    }

    @Test
    @DisplayName("4. 单应记 −7.4、凭证整额记到 5001：判 WRONG_COUNTER_SUBJECT，金额 −7.4")
    void counterSubjectWrittenTo5001() {
        long doc = adjust("CA-RR-0004", "WO-RR-0004", "-3.7", "-3.7");
        // 真机 CA20261218-006 形态：贷 1405 3.7 + 贷 6401 3.7 + 借 5001 7.4，5002 一分未动
        voucher("COST_ADJUST", "CA-RR-0004", "1405:C:3.7", "6401:C:3.7", "5001:D:7.4");

        RevaluationReconcileView v = reconcile();

        assertEquals(0, v.getMissingVouchers().getDocCount(), "有凭证，不该判成「缺凭证」");
        assertEquals(1, v.getWrongCounterSubject().getDocCount());
        assertAmount("-7.4", v.getWrongCounterSubject().getAmount(), "应记 −7.4 − 净额 0 = −7.4");
        assertAmount("0", v.getVoucherResidual(), "残差衡量「未归因」部分，7.4 已被 wrong 归因 → 残差 0");
        assertTrue(v.isIdentityHolds());
        assertTrue(v.isRepairable(), "归因完整，可以补");
    }

    @Test
    @DisplayName("5. 一张单同时缺已实现流水 + 凭证记错：两个 gapType 都要出现（真机 006 形态）")
    void oneDocCanCarryTwoGaps() {
        long doc = adjust("CA-RR-0005", "WO-RR-0005", "-3.7", "-3.7");
        voucher("COST_ADJUST", "CA-RR-0005", "1405:C:3.7", "6401:C:3.7", "5001:D:7.4");

        RevaluationReconcileView v = reconcile();

        RevaluationReconcileView.GapRow row = v.getRows().stream()
                .filter(r -> "CA-RR-0005".equals(r.getDocNo()))
                .findFirst().orElseThrow();
        assertEquals(2, row.getGapTypes().size(), "既要补流水、又要订正对方科目：" + row.getGapTypes());
        assertTrue(row.getGapTypes().contains("MISSING_REALIZED_FLOW"));
        assertTrue(row.getGapTypes().contains("WRONG_COUNTER_SUBJECT"));
    }

    @Test
    @DisplayName("6. 一整套凭证都没有：判 MISSING_VOUCHER，金额 = 单应记")
    void docWithoutVoucher() {
        long doc = adjust("CA-RR-0006", "WO-RR-0006", "24", "0");

        RevaluationReconcileView v = reconcile();

        assertEquals(1, v.getMissingVouchers().getDocCount());
        assertAmount("24", v.getMissingVouchers().getAmount());
        assertAmount("0", v.getVoucherResidual(), "应记 24 − 凭证 0 − 缺凭证 24 = 0，缺口已完整归因");
        assertTrue(v.isIdentityHolds());
        assertEquals(1, v.getRows().size());
    }

    @Test
    @DisplayName("7. 单应记为 0 且无凭证：不进缺口清单（0 金额不该出凭证）")
    void zeroAmountDocIsNotAGap() {
        adjust("CA-RR-0007", "WO-RR-0007", "0", "0");

        RevaluationReconcileView v = reconcile();

        assertEquals(0, v.getMissingVouchers().getDocCount());
        assertEquals(0, v.getRows().size());
        assertTrue(v.isIdentityHolds());
        assertFalse(v.isRepairable());
    }

    // ---------------------------------------------------------------- 补流水

    @Test
    @DisplayName("8. 补流水：给部分出库单补 COST_REALIZED，金额取单上已实现、时间取单据日期")
    void repairFlowsCreatesRealizedFlow() {
        long doc = adjust("CA-RR-0008", "WO-RR-0008", "12.5", "9.5");

        RevaluationRepairResult r = service.repairFlows(PERIOD);

        assertEquals(1, r.getRepaired());
        assertAmount("9.5", r.getRepairedAmount());
        assertEquals("CREATED", r.getItems().get(0).getResult());

        BigDecimal flow = jdbc.queryForObject(
                "SELECT cost_amount FROM inv_transaction WHERE trans_type='COST_REALIZED' AND biz_no=?",
                BigDecimal.class, "CA-RR-0008");
        assertAmount("9.5", flow);
        // 日期必须是单据日期，不能是 now()——否则当月报表取不到这笔
        LocalDateTime docTime = jdbc.queryForObject(
                "SELECT created_time FROM inv_cost_adjust WHERE doc_no=?", LocalDateTime.class, "CA-RR-0008");
        LocalDateTime transTime = jdbc.queryForObject(
                "SELECT trans_time FROM inv_transaction WHERE trans_type='COST_REALIZED' AND biz_no=?",
                LocalDateTime.class, "CA-RR-0008");
        assertEquals(docTime, transTime, "流水时间必须等于单据日期（造数里是本期锚点，不是写入时刻）");

        RevaluationReconcileView after = reconcile();
        assertAmount("0", after.getMissingRealizedFlows().getAmount(), "补完后漏记流水归零");
        assertAmount("22", after.getFlowAmount(), "流水侧 12.5 + 9.5");
        assertAmount("0", after.getFlowResidual());
    }

    @Test
    @DisplayName("9. 补流水幂等：连跑两次只写一条")
    void repairFlowsIsIdempotent() {
        long doc = adjust("CA-RR-0009", "WO-RR-0009", "12.5", "9.5");

        service.repairFlows(PERIOD);
        RevaluationRepairResult second = service.repairFlows(PERIOD);

        assertEquals(0, second.getRepaired(), "第二次不该再写");
        assertEquals(1, second.getSkipped());
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM inv_transaction WHERE trans_type='COST_REALIZED' AND biz_no=?",
                Integer.class, "CA-RR-0009");
        assertEquals(1, count, "只能有一条，不能双算");
    }

    @Test
    @DisplayName("10. 反向验证：全出库单（diff=0）即使没有流水也不补——补了就是双算 752.14")
    void fullyRealizedDocIsNeverRepaired() {
        adjust("CA-RR-0010", "WO-RR-0010", "0", "7");
        // 故意不写 COST_REALIZED：模拟历史脏数据
        RevaluationRepairResult r = service.repairFlows(PERIOD);

        assertEquals(0, r.getRepaired(), "diff=0 的单不在补账集合里");
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM inv_transaction WHERE trans_type='COST_REALIZED' AND biz_no=?",
                Integer.class, "CA-RR-0010");
        assertEquals(0, count);
    }

    @Test
    @DisplayName("11. 补充流水后闸门的 flow 侧认得出（biz_id 必须跳到入库流水，不能等于单据 trans_id）")
    void repairedFlowIsVisibleToGate() {
        long doc = adjust("CA-RR-0011", "WO-RR-0011", "12.5", "9.5");
        service.repairFlows(PERIOD);

        // 单据 trans_id 指向的是本单那笔 COST_ADJ 流水，不是入库流水；补的流水要再跳一层
        Long docTransId = jdbc.queryForObject(
                "SELECT trans_id FROM inv_cost_adjust WHERE doc_no=?", Long.class, "CA-RR-0011");
        Long repairedBizId = jdbc.queryForObject(
                "SELECT biz_id FROM inv_transaction WHERE trans_type='COST_REALIZED' AND biz_no=?",
                Long.class, "CA-RR-0011");
        assertEquals(INBOUND, repairedBizId, "biz_id 必须指向完工入库流水");
        assertNotEquals(docTransId, repairedBizId, "不能拿单据 trans_id 顶替（真机补完仍差 955.14 就是这个 bug）");

        BigDecimal flowTotal = jdbc.queryForObject(
                "SELECT COALESCE(SUM(cost_amount),0) FROM inv_transaction WHERE trans_type IN "
                        + "('COST_ADJ','COST_REALIZED') AND biz_id IN (SELECT id FROM inv_transaction "
                        + "WHERE trans_type='MES_IN' AND biz_type='MES_WORK_ORDER')",
                BigDecimal.class);
        assertAmount("22", flowTotal, "补的那条 biz_id 必须指向入库流水，否则 M127/M128 的取数口看不到它");
    }

    // ---------------------------------------------------------------- 补凭证

    @Test
    @DisplayName("12. 补凭证：缺凭证的补一张、对方科目错的不改原凭证而是补订正凭证")
    void repairVouchersFixesBothKinds() {
        long missing = adjust("CA-RR-0012", "WO-RR-0012", "24", "0");
        long wrong = adjust("CA-RR-0013", "WO-RR-0013", "-3.7", "-3.7");
        voucher("COST_ADJUST", "CA-RR-0013", "1405:C:3.7", "6401:C:3.7", "5001:D:7.4");

        RevaluationRepairResult r = service.repairVouchers(PERIOD);

        assertEquals(2, r.getRepaired(), "一张补凭证、一张补订正");
        Integer originals = jdbc.queryForObject(
                "SELECT COUNT(*) FROM fin_voucher WHERE biz_no='CA-RR-0013'", Integer.class);
        assertEquals(1, originals, "原凭证必须保留（审计要留痕）");
        Integer fixes = jdbc.queryForObject(
                "SELECT COUNT(*) FROM fin_voucher WHERE biz_no='CA-RR-0013-FIX'", Integer.class);
        assertEquals(1, fixes, "订正凭证用 -FIX 后缀");
        BigDecimal fixedDebit = jdbc.queryForObject(
                "SELECT COALESCE(SUM(l.debit_amount),0) FROM fin_voucher_line l JOIN fin_voucher v "
                        + "ON v.id=l.voucher_id WHERE v.biz_no='CA-RR-0013-FIX' AND l.subject_code='5002'",
                BigDecimal.class);
        assertAmount("7.4", fixedDebit, "单应记 −7.4 → 订正凭证借 5002 7.4（冲掉原凭证的贷 5001 方向）");

        RevaluationReconcileView after = reconcile();
        assertEquals(0, after.getMissingVouchers().getDocCount());
        assertEquals(0, after.getWrongCounterSubject().getDocCount(), "订正凭证的钱已归到原单头上");
        assertAmount("0", after.getVoucherResidual(), "凭证侧补齐后必须平");
        // 只补凭证不会顺手补流水：这两件事必须分开做，否则「补凭证」会悄悄改动存货侧口径。
        // 流水侧残差仍是 0（应记 −7.4 = COST_ADJ −3.7 − 漏记已实现 −3.7 已完整归因），
        // 但「漏记流水」这一格还挂着 1 张，得再跑一次 repair-flows 才清
        assertAmount("0", after.getFlowResidual(), "缺口已完整归因，残差为 0");
        assertEquals(1, after.getMissingRealizedFlows().getDocCount(), "repair-vouchers 不该动流水侧");
        assertAmount("-3.7", after.getMissingRealizedFlows().getAmount());
    }

    @Test
    @DisplayName("13. 补凭证幂等：第二次全部跳过")
    void repairVouchersIsIdempotent() {
        long doc = adjust("CA-RR-0014", "WO-RR-0014", "24", "0");

        service.repairVouchers(PERIOD);
        RevaluationRepairResult second = service.repairVouchers(PERIOD);

        assertEquals(0, second.getRepaired(), "第二次不该再写");
        assertEquals(1, second.getSkipped());
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM fin_voucher WHERE biz_no='CA-RR-0014'", Integer.class);
        assertEquals(1, count);
    }

    // ---------------------------------------------------------------- 内部

    private RevaluationReconcileView reconcile() {
        return service.reconcile(PERIOD);
    }

    private void material(Long id, String code, String name) {
        jdbc.update("INSERT INTO base_material (id, tenant_id, code, name, unit, status, deleted) "
                + "VALUES (?, 1, ?, ?, 'PCS', 'ENABLED', FALSE)", id, code, name);
    }

    private void warehouse(Long id, String code, String name) {
        jdbc.update("INSERT INTO base_warehouse (id, tenant_id, code, name, status, deleted) "
                + "VALUES (?, 1, ?, ?, 'ENABLED', FALSE)", id, code, name);
    }

    /** 全部单据共享一条完工入库流水：M129 的补账要挂回这条流水上 */
    /**
     * 造数锚点：落在<b>本期内</b>且不晚于今天。
     *
     * <p>为什么不能用 {@code now().minusDays(2)}：{@code CostRevaluationReconcileService.loadDocs}
     * 按 {@code created_time ∈ [本月1日, 下月1日)} 过滤，月初头两天跑测试时「2 天前」已经掉到
     * 上个月，本期直接取不到单据（2027-01-01 实跑时 13 例红 10 就是这个）。</p>
     */
    private static final LocalDate DOC_DAY = YearMonth.now().atDay(1).isBefore(LocalDate.now())
            ? YearMonth.now().atDay(1) : LocalDate.now();

    /** 造数时间：同一天内的不同时刻，保持「入库 → 重估 → 实现」的先后顺序 */
    private static LocalDateTime at(int hour) {
        return DOC_DAY.atTime(hour, 0);
    }

    private void inboundFlow() {
        jdbc.update("INSERT INTO inv_transaction (id, tenant_id, material_id, warehouse_id, trans_type, "
                + "biz_type, biz_id, biz_no, quantity, cost_amount, balance_qty, trans_time, deleted) "
                + "VALUES (?, 1, ?, ?, 'MES_IN', 'MES_WORK_ORDER', ?, 'WO-INBOUND', 10, 100, 10, ?, FALSE)",
                INBOUND, MATERIAL, WAREHOUSE, INBOUND, at(9));
    }

    /**
     * 造一张重估单，<b>按真机形态强调两层指针</b>：单据 {@code trans_id} → 本单那笔
     * {@code COST_ADJ} 流水 → 该流水的 {@code biz_id} = 完工入库流水。
     *
     * <p>第一版夹具图省事把 {@code trans_id} 直接写成入库流水 id（单跳），于是
     * {@code repairFlows} 拿 {@code trans_id} 当 {@code biz_id} 也能过——真机上补完流水，
     * M127/M128 的取数口一笔也看不见（真机残差仍是 955.14 才暴露）。夹具必须照真机形状造。
     */
    private long adjust(String docNo, String workOrderNo, String diff, String realized) {
        long adjFlowId = seq.incrementAndGet();
        if (new BigDecimal(diff).signum() != 0) {
            jdbc.update("INSERT INTO inv_transaction (id, tenant_id, material_id, warehouse_id, trans_type, "
                    + "biz_type, biz_id, biz_no, quantity, cost_amount, balance_qty, trans_time, deleted) "
                    + "VALUES (?, 1, ?, ?, 'COST_ADJ', 'MES_WORK_ORDER', ?, ?, 0, ?, 0, ?, FALSE)",
                    adjFlowId, MATERIAL, WAREHOUSE, INBOUND, docNo,
                    new BigDecimal(diff), at(11));
        }
        long id = seq.incrementAndGet();
        jdbc.update("INSERT INTO inv_cost_adjust (id, tenant_id, doc_no, work_order_no, material_id, "
                + "warehouse_id, batch_no, quantity, revalued_qty, diff_amount, realized_diff_amount, "
                + "realized_qty, trans_id, status, created_time, deleted) "
                + "VALUES (?, 1, ?, ?, ?, ?, NULL, 10, 0, ?, ?, 1, ?, 'ADJUSTED', ?, FALSE)",
                id, docNo, workOrderNo, MATERIAL, WAREHOUSE, new BigDecimal(diff),
                new BigDecimal(realized), adjFlowId, at(12));
        return id;
    }

    private void realizedFlow(String docNo, String amount) {
        jdbc.update("INSERT INTO inv_transaction (id, tenant_id, material_id, warehouse_id, trans_type, "
                + "biz_type, biz_id, biz_no, quantity, cost_amount, balance_qty, trans_time, deleted) "
                + "VALUES (?, 1, ?, ?, 'COST_REALIZED', 'MES_WORK_ORDER', ?, ?, 0, ?, 0, ?, FALSE)",
                seq.incrementAndGet(), MATERIAL, WAREHOUSE, INBOUND, docNo,
                new BigDecimal(amount), at(13));
    }

    private void voucher(String bizType, String bizNo, String... legs) {
        long id = seq.incrementAndGet();
        String docNo = "PZ-RR-" + id;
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
                    parts[0], "测试科目" + parts[0],
                    isDebit ? amount : BigDecimal.ZERO,
                    isDebit ? BigDecimal.ZERO : amount);
        }
    }

    private static void assertAmount(String expected, BigDecimal actual) {
        assertAmount(expected, actual, null);
    }

    private static void assertAmount(String expected, BigDecimal actual, String hint) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual == null ? BigDecimal.ZERO : actual),
                (hint == null ? "" : hint + "：") + "期望 " + expected + "、实际 " + actual);
    }
}
