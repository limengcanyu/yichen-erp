package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.service.FinanceService;
import com.yichen.framework.config.TenantContext;
import com.yichen.report.dto.ProductionCostAccountView;
import com.yichen.report.dto.ProductionCostAnomalyView;
import com.yichen.report.dto.ProductionCostFlowView;
import com.yichen.report.dto.ProductionCostSummaryView;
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
import java.time.YearMonth;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M76 生产成本月结与在制品对账：16 例。
 *
 * <p>口径见 {@code docs/production-cost-summary-design.md} §3（D1–D16）与 §6（T1–T16）。
 * 造数一律直接写流水 / 归集单 / 分配单 / 凭证，因为本报表是**纯查询**：要验证的是
 * 「各种脏数据下这条对账等式还成不成立、异常项报不报」，走业务链路造不出「账实不符」。
 */
class ProductionCostSummaryTest extends PostgresIntegrationTest {

    private static final String PERIOD = "2026-06";
    private static final LocalDate PERIOD_FIRST = LocalDate.of(2026, 6, 1);
    private static final Long MATERIAL = 991101L;
    private static final Long RAW = 991102L;
    private static final Long WAREHOUSE = 991103L;

    @Autowired private ProductionCostSummaryService service;
    @Autowired private FinanceService financeService;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;

    private final AtomicLong seq = new AtomicLong(991200L);

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        warehouse(WAREHOUSE, "PC-WH", "生产成本测试仓");
        material(MATERIAL, "PC-FG", "生产成本成品");
        material(RAW, "PC-RM", "生产成本原料");
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ------------------------------------------------------------ T1 ~ T4

    @Test
    @DisplayName("T1 干净期间：领料、完工、归集、分配、重估闭环，在制为 0、无差额、无 WARN")
    void cleanPeriodBalanced() {
        issue("MO-M76-1", "100", PERIOD_FIRST.atTime(10, 0));
        long receiptId1 = receipt("MO-M76-1", "100", PERIOD_FIRST.atTime(16, 0));
        collect("40");
        allocate("40");
        // 真实闭环：分配到 5002 的制造费用靠重估转进 1405（M59-B 的 借1405/贷5002）
        revaluation(receiptId1, "MO-M76-1", "40", PERIOD_FIRST.atTime(18, 0));
        postVoucher("5001", "1405", "100");
        postVoucher("1405", "5001", "100");
        postVoucher("5101", "1602", "40");
        postVoucher("5002", "5101", "40");
        postVoucher("1405", "5002", "40");

        ProductionCostSummaryView view = service.summary(PERIOD);

        assertEquals(0, new BigDecimal("100").compareTo(view.getPeriodFlow().getMaterialAmount()), "材料投入");
        assertEquals(0, new BigDecimal("100").compareTo(view.getPeriodFlow().getReceiptAmount()), "完工转出");
        assertEquals(0, new BigDecimal("40").compareTo(view.getPeriodFlow().getCollectedAmount()));
        assertEquals(0, new BigDecimal("40").compareTo(view.getPeriodFlow().getAllocatedAmount()));
        assertEquals(0, new BigDecimal("40").compareTo(view.getPeriodFlow().getRevaluationAmount()));
        assertEquals(0, BigDecimal.ZERO.compareTo(view.getWipGl()), "在制总账口径为 0");
        assertEquals(0, BigDecimal.ZERO.compareTo(view.getWipFlow()), "在制流水口径为 0");
        assertEquals(0, BigDecimal.ZERO.compareTo(view.getWipDiff()), "无差额");
        assertFalse(view.isHasWarn(), "干净期间不该有 WARN：" + view.getAnomalies());
    }

    @Test
    @DisplayName("T2 完工大于领料：5001 贷方余额 → 在制为负，WIP_NEGATIVE 报警")
    void receiptExceedsIssueFlagsNegativeWip() {
        issue("MO-M76-2", "100", PERIOD_FIRST.atTime(10, 0));
        receipt("MO-M76-2", "150", PERIOD_FIRST.atTime(16, 0));
        postVoucher("5001", "1405", "100");
        postVoucher("1405", "5001", "150");

        ProductionCostSummaryView view = service.summary(PERIOD);

        assertEquals(0, new BigDecimal("-50").compareTo(view.getWipGl()), "5001 贷方 50 = 在制负 50");
        assertEquals(0, new BigDecimal("-50").compareTo(view.getWipFlow()), "流水口径同样 −50");
        assertEquals(0, BigDecimal.ZERO.compareTo(view.getWipDiff()), "两边一致，不是账实不符");
        assertTrue(anomaly(view, "WIP_NEGATIVE").isWarn(), "负在制必须 WARN");
        assertEquals(0, new BigDecimal("-50").compareTo(anomaly(view, "WIP_NEGATIVE").getAmount()));
    }

    @Test
    @DisplayName("T3 归集等于分配：不报 ALLOC_NE_COLLECT")
    void collectedEqualsAllocatedNoWarn() {
        receipt("MO-M76-3", "100", PERIOD_FIRST.atTime(10, 0));
        collect("60");
        allocate("60");

        ProductionCostSummaryView view = service.summary(PERIOD);

        assertNull(findAnomaly(view, "ALLOC_NE_COLLECT"), "归集 = 分配不该报差异");
        assertEquals(0, new BigDecimal("60").compareTo(view.getPeriodFlow().getCollectedAmount()));
    }

    @Test
    @DisplayName("T4 分配不等于归集：ALLOC_NE_COLLECT 报差额，且 5101 / 5002 的对账差额指向它")
    void allocatedNotEqualCollected() {
        receipt("MO-M76-4", "100", PERIOD_FIRST.atTime(10, 0));
        collect("60");
        allocate("50");
        postVoucher("5101", "1602", "60");
        postVoucher("5002", "5101", "50");

        ProductionCostSummaryView view = service.summary(PERIOD);

        assertTrue(anomaly(view, "ALLOC_NE_COLLECT").isWarn());
        assertEquals(0, new BigDecimal("-10").compareTo(anomaly(view, "ALLOC_NE_COLLECT").getAmount()),
                "分配 50 − 归集 60 = −10");
        ProductionCostAccountView overhead = account(view, "5101");
        assertEquals(0, new BigDecimal("10").compareTo(overhead.getShouldAmount()), "5101 应记 60 − 50 = 10");
        assertEquals(0, new BigDecimal("10").compareTo(overhead.getActualAmount()), "总账也是 10（借 5101 60 / 贷 50）");
        assertEquals(0, BigDecimal.ZERO.compareTo(overhead.getDiff()), "这一项本身对得上");
    }

    // ------------------------------------------------------------ T5 ~ T8

    @Test
    @DisplayName("T5 重估符号：COST_ADJ 调高成本 → 5002 应记 = 分配 − 重估，5001 应记同步减少")
    void revaluationSignFlows() {
        long issueId5 = issue("MO-M76-5", "100", PERIOD_FIRST.atTime(10, 0));
        // 完工流水被重估改成 120（成本调高），而凭证在重估前已按 100 记过 —— 真机就是这个形状
        long receiptId5 = receipt("MO-M76-5", "120", PERIOD_FIRST.atTime(16, 0));
        revaluation(receiptId5, "MO-M76-5", "20", PERIOD_FIRST.atTime(18, 0));
        // 另一笔重估挂在领料流水上（M22-B 存货单价重估）：只动存货计价，不许进 5002
        revaluation(issueId5, "MI-M76-5", "-30", PERIOD_FIRST.atTime(19, 0), RAW);
        postVoucher("5001", "1405", "100");
        postVoucher("1405", "5001", "100");

        ProductionCostSummaryView view = service.summary(PERIOD);

        assertEquals(0, new BigDecimal("20").compareTo(view.getPeriodFlow().getRevaluationAmount()), "重估 +20");
        assertEquals(1, view.getPeriodFlow().getRevaluationCount(),
                "只算挂在完工入库上的重估，领料那笔 −30 不进 5002");
        ProductionCostAccountView p = account(view, "5001");
        assertEquals(0, new BigDecimal("-20").compareTo(p.getShouldAmount()), "5001 应记 100 − 120");
        assertEquals(0, new BigDecimal("20").compareTo(p.getDiff()), "总账 0 − 应记 −20 = +20");
        assertNotNull(p.getCause());
        assertTrue(p.getCause().contains("重估"), "有重估流水时归因要指向重估：" + p.getCause());
        // 5002 应记 = 分配 0 − 重估 20 = −20；总账 0 → 差 +20（重估把费用转走了但没分配过）
        ProductionCostAccountView v = account(view, "5002");
        assertEquals(0, new BigDecimal("-20").compareTo(v.getShouldAmount()), "5002 应记 0 − 20");
        assertEquals(0, new BigDecimal("20").compareTo(v.getDiff()), "总账 0 − 应记 −20 = +20");
        assertNotNull(v.getCause());
    }

    @Test
    @DisplayName("T6 0.01 边界：差 0.009 不报、差 0.02 报（坑 42 阈值按显示精度）")
    void diffThresholdAtCent() {
        // 领料 10.009、完工 10、账上什么都没记：在制流水 0.009、总账 0 → 差 −0.009
        issue("MO-M76-6", "10.009", PERIOD_FIRST.atTime(10, 0));
        receipt("MO-M76-6", "10", PERIOD_FIRST.atTime(16, 0));

        ProductionCostSummaryView tiny = service.summary(PERIOD);
        assertEquals(0, new BigDecimal("-0.0090").compareTo(tiny.getWipDiff()), "差 −0.009");
        assertNull(findAnomaly(tiny, "WIP_MISMATCH"), "不到 1 分钱不报");

        issue("MO-M76-6b", "10.02", PERIOD_FIRST.atTime(11, 0));
        receipt("MO-M76-6b", "10", PERIOD_FIRST.atTime(17, 0));
        ProductionCostSummaryView bigger = service.summary(PERIOD);
        assertEquals(0, new BigDecimal("-0.0290").compareTo(bigger.getWipDiff()), "累计差 −0.029");
        assertNotNull(findAnomaly(bigger, "WIP_MISMATCH"), "超过 1 分钱要报");
    }

    @Test
    @DisplayName("T7 完工分项：三列全空计入 unsplit，只有一列非空不计（MES 部分推送不算缺）")
    void receiptUnsplitOnlyWhenAllNull() {
        issue("MO-M76-7", "100", PERIOD_FIRST.atTime(9, 0));
        receipt("MO-M76-7a", "60", PERIOD_FIRST.atTime(10, 0), null, null, null);
        receipt("MO-M76-7b", "40", PERIOD_FIRST.atTime(11, 0), "25", null, null);

        ProductionCostSummaryView view = service.summary(PERIOD);

        assertEquals(2, view.getPeriodFlow().getReceiptCount());
        assertEquals(1, view.getPeriodFlow().getReceiptUnsplitCount(), "只有全空那笔算缺分项");
        ProductionCostAnomalyView unsplit = view.getAnomalies().stream()
                .filter(a -> "RECEIPT_UNSPLIT".equals(a.getCode())).findFirst().orElseThrow();
        // M86：金额列改成「缺材料分项的完工额」（= 完工总额 − 已有分项的完工额），
        // 因为缺陷现在只说材料分项，人工要知道该补多少钱，只报笔数没法核（60 全空、40 有分项 → 60）
        assertEquals(0, new BigDecimal("60").compareTo(unsplit.getAmount()),
                "缺分项金额 = 完工总额 100 − 已有分项的 40");
        assertTrue(unsplit.getMessage().contains("材料"), "缺的是材料分项，不是「分项」笼统说法");
        assertTrue(anomaly(view, "RECEIPT_UNSPLIT").getLevel().equals("INFO"), "只是提示，不阻断");
    }

    @Test
    @DisplayName("T8 期间边界 [from,to)：上月最后一秒不算本期、本期首日零点算本期")
    void periodBoundaryHalfOpen() {
        issue("MO-M76-8a", "100", LocalDateTime.of(2026, 5, 31, 23, 59, 59));
        issue("MO-M76-8b", "200", LocalDateTime.of(2026, 6, 1, 0, 0, 0));

        ProductionCostSummaryView view = service.summary(PERIOD);

        assertEquals(1, view.getPeriodFlow().getMaterialCount(), "只有本期首日那笔");
        assertEquals(0, new BigDecimal("200").compareTo(view.getPeriodFlow().getMaterialAmount()));
        assertEquals(2, view.getYtdFlow().getMaterialCount(), "累计把上月那笔算进来");
        assertEquals(0, new BigDecimal("300").compareTo(view.getYtdFlow().getMaterialAmount()));
    }

    // ------------------------------------------------------------ T9 ~ T12

    @Test
    @DisplayName("T9 期间格式非法：抛 10001，不返回半张表")
    void invalidPeriodRejected() {
        BusinessException ex = assertThrows(BusinessException.class, () -> service.summary("2026-13"));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertThrows(BusinessException.class, () -> service.summary("202606"));
    }

    @Test
    @DisplayName("T10 未来期间：不报错，partial=true 让页面提示（D11，纯查询不拦）")
    void futurePeriodPartial() {
        String future = YearMonth.now().plusMonths(2).toString();
        ProductionCostSummaryView view = service.summary(future);

        assertTrue(view.isPartial(), "未来期间标记 partial");
        assertEquals(0, BigDecimal.ZERO.compareTo(view.getWipGl()), "没有数据就是 0，不是 500");
        assertFalse(view.isHasWarn(), "空数据不该有 WARN");
    }

    @Test
    @DisplayName("T11 已关账期间照常出数：报表是只读的，不认关账状态")
    void closedPeriodStillReadable() {
        issue("MO-M76-11", "100", PERIOD_FIRST.atTime(10, 0));
        postVoucher("5001", "1405", "100");
        closePeriod();

        ProductionCostSummaryView view = service.summary(PERIOD);

        assertEquals(0, new BigDecimal("100").compareTo(view.getPeriodFlow().getMaterialAmount()));
        assertEquals(0, new BigDecimal("100").compareTo(view.getWipGl()), "关账不影响读");
    }

    @Test
    @DisplayName("T12 空期间：全 0、无异常、不报错")
    void emptyPeriod() {
        ProductionCostSummaryView view = service.summary("2025-01");

        assertEquals(0, BigDecimal.ZERO.compareTo(view.getPeriodFlow().getMaterialAmount()));
        assertEquals(0, view.getPeriodFlow().getReceiptCount());
        assertEquals(0, BigDecimal.ZERO.compareTo(view.getWipGl()));
        assertEquals(0, BigDecimal.ZERO.compareTo(view.getWipFlow()));
        assertEquals(0, view.getAnomalies().size(), "没有业务就不该有异常：" + view.getAnomalies());
        assertEquals(3, view.getAccounts().size(), "三科目对账行始终给全");
        assertFalse(view.getAccounts().get(0).getSubjectName().isBlank(), "科目名取科目表，取不到用兜底名");
    }

    // ------------------------------------------------------------ T13 ~ T16

    @Test
    @DisplayName("T13 红冲负数：负数量负金额的领料照常汇总，不因符号报错")
    void reversalNegativeAmounts() {
        issue("MO-M76-13", "100", PERIOD_FIRST.atTime(10, 0));
        issue("MO-M76-13R", "-30", PERIOD_FIRST.atTime(12, 0));
        receipt("MO-M76-13", "70", PERIOD_FIRST.atTime(16, 0));
        postVoucher("5001", "1405", "70");
        postVoucher("1405", "5001", "70");

        ProductionCostSummaryView view = service.summary(PERIOD);

        assertEquals(2, view.getPeriodFlow().getMaterialCount(), "两笔都在");
        assertEquals(0, new BigDecimal("70").compareTo(view.getPeriodFlow().getMaterialAmount()), "100 − 30");
        assertEquals(0, BigDecimal.ZERO.compareTo(view.getWipDiff()), "红冲后仍然对平");
        assertFalse(view.isHasWarn());
    }

    @Test
    @DisplayName("T14 全平：三科目应记 = 实记，accounts 的 cause 全为空")
    void allAccountsReconciled() {
        issue("MO-M76-14", "100", PERIOD_FIRST.atTime(10, 0));
        long receiptId14 = receipt("MO-M76-14", "80", PERIOD_FIRST.atTime(16, 0));
        collect("30");
        allocate("30");
        revaluation(receiptId14, "MO-M76-14", "30", PERIOD_FIRST.atTime(18, 0));
        postVoucher("5001", "1405", "100");
        postVoucher("1405", "5001", "80");
        postVoucher("5101", "1602", "30");
        postVoucher("5002", "5101", "30");
        postVoucher("1405", "5002", "30");

        ProductionCostSummaryView view = service.summary(PERIOD);

        assertEquals(3, view.getAccounts().size());
        for (ProductionCostAccountView row : view.getAccounts()) {
            assertEquals(0, BigDecimal.ZERO.compareTo(row.getDiff()),
                    row.getSubjectCode() + " 差额应为 0");
            assertNull(row.getCause(), row.getSubjectCode() + " 无差额不该有归因");
        }
        assertEquals(0, new BigDecimal("20").compareTo(view.getWipGl()), "在制 = 100 − 80");
        assertEquals(0, new BigDecimal("20").compareTo(view.getWipFlow()), "流水口径也是 20");
        assertFalse(view.isHasWarn());
    }

    @Test
    @DisplayName("T15 退料识别：source_biz_no 非空的入库进「退料」单列，不进完工")
    void materialReturnSeparated() {
        issue("MO-M76-15", "100", PERIOD_FIRST.atTime(9, 0));
        // 退料：MES_IN + MES_WORK_ORDER，但带原领料单号（M59-A D3 就是这么发的）
        receipt("MO-M76-15R", "20", PERIOD_FIRST.atTime(10, 0), null, null, null, "MI-M76-15");
        receipt("MO-M76-15", "80", PERIOD_FIRST.atTime(11, 0));

        ProductionCostSummaryView view = service.summary(PERIOD);

        ProductionCostFlowView flow = view.getPeriodFlow();
        assertEquals(1, flow.getMaterialReturnCount(), "退料单列 1 笔");
        assertEquals(0, new BigDecimal("20").compareTo(flow.getMaterialReturnAmount()));
        assertEquals(1, flow.getReceiptCount(), "完工只算 1 笔");
        assertEquals(0, new BigDecimal("80").compareTo(flow.getReceiptAmount()));
        assertEquals(0, new BigDecimal("80").compareTo(flow.getMaterialAmount()), "材料投入 100 − 退料 20");
    }

    @Test
    @DisplayName("T16 退料大于领料：材料投入转负，报表不报错也不静默吞掉")
    void materialReturnOverIssue() {
        issue("MO-M76-16", "50", PERIOD_FIRST.atTime(9, 0));
        receipt("MO-M76-16R", "70", PERIOD_FIRST.atTime(10, 0), null, null, null, "MI-M76-16");

        ProductionCostSummaryView view = service.summary(PERIOD);

        assertEquals(0, new BigDecimal("-20").compareTo(view.getPeriodFlow().getMaterialAmount()),
                "50 − 70 = −20");
        assertEquals(0, new BigDecimal("70").compareTo(view.getPeriodFlow().getMaterialReturnAmount()));
        assertEquals(0, new BigDecimal("-20").compareTo(account(view, "5001").getShouldAmount()));
    }

    @Test
    @DisplayName("T17 余额按截止日截断：查上一期间不能把本期凭证的余额算进来")
    void balanceIsCutOffByPeriodEnd() {
        // 6 月一张借 5001 / 贷 1405 的手工凭证（500）
        postVoucher("5001", "1405", "500");

        ProductionCostSummaryView june = service.summary(PERIOD);
        assertEquals(0, new BigDecimal("500").compareTo(june.getWipGl()),
                "借 5001 500 → 在制（借方余额）+500，实际 " + june.getWipGl());
        assertEquals(0, BigDecimal.ZERO.compareTo(june.getPeriodFlow().getMaterialAmount()),
                "这张手工凭证不是领料流水，材料投入仍是 0");

        // 5 月：凭证在 6 月，5 月末余额必须是 0——曾因余额查询漏了 voucher_date 截止，
        // 任何期间都返回全量余额，表现为「11 月也显示 12 月的 −1,081.55」
        ProductionCostSummaryView may = service.summary("2026-05");
        assertEquals(0, BigDecimal.ZERO.compareTo(may.getWipGl()),
                "5 月不能看到 6 月的凭证余额，实际 " + may.getWipGl());
        assertEquals(0, BigDecimal.ZERO.compareTo(account(may, "5001").getActualAmount()));
        assertEquals(0, BigDecimal.ZERO.compareTo(account(may, "5001").getVoucherDebit()),
                "凭证借方发生额也要按期间截止，实际 " + account(may, "5001").getVoucherDebit());
        assertEquals(0, may.getAnomalies().size(), "5 月没有业务不该报负数在制：" + may.getAnomalies());
    }

    // ---------------------------------------------------------------- 造数

    private long issue(String bizNo, String amount, LocalDateTime time) {
        BigDecimal value = new BigDecimal(amount);
        long id = seq.incrementAndGet();
        jdbc.update("""
                INSERT INTO inv_transaction (id, tenant_id, material_id, warehouse_id, trans_type,
                    biz_type, biz_id, biz_no, quantity, cost_amount, balance_qty, trans_time, deleted)
                VALUES (?, 1, ?, ?, 'MES_OUT', 'MES_ISSUE', ?, ?, ?, ?, 0, ?, FALSE)
                """, id, RAW, WAREHOUSE, id, bizNo,
                value.abs().negate(), value, time);
        return id;
    }

    private long receipt(String bizNo, String amount, LocalDateTime time) {
        return receipt(bizNo, amount, time, null, null, null);
    }

    private long receipt(String bizNo, String amount, LocalDateTime time,
                         String materialCost, String laborCost, String overheadCost) {
        return receipt(bizNo, amount, time, materialCost, laborCost, overheadCost, null);
    }

    private long receipt(String bizNo, String amount, LocalDateTime time,
                         String materialCost, String laborCost, String overheadCost, String sourceBizNo) {
        BigDecimal value = new BigDecimal(amount);
        long id = seq.incrementAndGet();
        jdbc.update("""
                INSERT INTO inv_transaction (id, tenant_id, material_id, warehouse_id, trans_type,
                    biz_type, biz_id, biz_no, quantity, cost_amount, balance_qty, trans_time,
                    material_cost_amount, labor_cost_amount, overhead_cost_amount,
                    source_biz_no, deleted)
                VALUES (?, 1, ?, ?, 'MES_IN', 'MES_WORK_ORDER', ?, ?, ?, ?, 0, ?, ?, ?, ?, ?, FALSE)
                """, id, MATERIAL, WAREHOUSE, id, bizNo,
                value.abs(), value, time,
                materialCost == null ? null : new BigDecimal(materialCost),
                laborCost == null ? null : new BigDecimal(laborCost),
                overheadCost == null ? null : new BigDecimal(overheadCost),
                sourceBizNo);
        return id;
    }

    /** 成本重估：{@code bizId} 指向被重估的那条流水——只有挂在完工入库上的重估才进 5002 */
    private void revaluation(long targetTxId, String bizNo, String amount, LocalDateTime time) {
        revaluation(targetTxId, bizNo, amount, time, MATERIAL);
    }

    private void revaluation(long targetTxId, String bizNo, String amount, LocalDateTime time, Long materialId) {
        BigDecimal value = new BigDecimal(amount);
        jdbc.update("""
                INSERT INTO inv_transaction (id, tenant_id, material_id, warehouse_id, trans_type,
                    biz_type, biz_id, biz_no, quantity, cost_amount, balance_qty, trans_time, deleted)
                VALUES (?, 1, ?, ?, 'COST_ADJ', 'COST_ADJUST', ?, ?, 0, ?, 0, ?, FALSE)
                """, seq.incrementAndGet(), materialId, WAREHOUSE, targetTxId, bizNo, value, time);
    }

    private void collect(String amount) {
        long periodId = seq.incrementAndGet();
        jdbc.update("""
                INSERT INTO inv_overhead_period (id, tenant_id, doc_no, period, status, total_amount, deleted)
                VALUES (?, 1, ?, ?, 'POSTED', ?, FALSE)
                """, periodId, "OH-M76-" + periodId, PERIOD, new BigDecimal(amount));
        jdbc.update("""
                INSERT INTO inv_overhead_item (id, tenant_id, period_id, line_no, status,
                    subject_code, subject_name, amount, deleted)
                VALUES (?, 1, ?, 1, 'NORMAL', '1602', '累计折旧', ?, FALSE)
                """, seq.incrementAndGet(), periodId, new BigDecimal(amount));
    }

    private void allocate(String amount) {
        long id = seq.incrementAndGet();
        jdbc.update("""
                INSERT INTO inv_overhead_allocation (id, tenant_id, doc_no, period, collect_id,
                    base_type, base_total, total_amount, status, deleted)
                VALUES (?, 1, ?, ?, ?, 'MATERIAL', 100, ?, 'APPLIED', FALSE)
                """, id, "OA-M76-" + id, PERIOD, id, new BigDecimal(amount));
    }

    private void postVoucher(String debitCode, String creditCode, String amount) {
        BigDecimal value = new BigDecimal(amount).setScale(4, java.math.RoundingMode.HALF_UP);
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType("MANUAL_ADJUST");
        req.setBizId(seq.incrementAndGet());
        req.setBizNo("PC-T-" + req.getBizId());
        req.setVoucherDate(PERIOD_FIRST.plusDays(5));

        VoucherPostRequest.Line debit = new VoucherPostRequest.Line();
        debit.setSummary("生产成本月结测试 借 " + debitCode);
        debit.setSubjectCode(debitCode);
        debit.setDebitAmount(value);
        VoucherPostRequest.Line credit = new VoucherPostRequest.Line();
        credit.setSummary("生产成本月结测试 贷 " + creditCode);
        credit.setSubjectCode(creditCode);
        credit.setCreditAmount(value);
        req.setLines(List.of(debit, credit));
        financeService.post(req);
    }

    private void closePeriod() {
        jdbc.update("""
                INSERT INTO fin_period (id, tenant_id, period, status, deleted)
                VALUES (?, 1, ?, 'CLOSED', FALSE)
                ON CONFLICT DO NOTHING
                """, seq.incrementAndGet(), PERIOD);
    }

    // ---------------------------------------------------------------- 断言辅助

    private ProductionCostAccountView account(ProductionCostSummaryView view, String code) {
        return view.getAccounts().stream().filter(a -> code.equals(a.getSubjectCode())).findFirst()
                .orElseThrow(() -> new AssertionError("没有科目 " + code));
    }

    private com.yichen.report.dto.ProductionCostAnomalyView anomaly(ProductionCostSummaryView view, String code) {
        com.yichen.report.dto.ProductionCostAnomalyView found = findAnomaly(view, code);
        if (found == null) {
            throw new AssertionError("没有异常项 " + code + "，实际：" + view.getAnomalies());
        }
        return found;
    }

    private com.yichen.report.dto.ProductionCostAnomalyView findAnomaly(ProductionCostSummaryView view,
                                                                        String code) {
        return view.getAnomalies().stream().filter(a -> code.equals(a.getCode())).findFirst().orElse(null);
    }

    private void material(Long id, String code, String name) {
        if (materialMapper.selectById(id) != null) {
            return;
        }
        BaseMaterial entity = new BaseMaterial();
        entity.setId(id);
        entity.setCode(code);
        entity.setName(name);
        entity.setUnit("PCS");
        entity.setStatus("ENABLED");
        entity.setDeleted(false);
        materialMapper.insert(entity);
    }

    private void warehouse(Long id, String code, String name) {
        if (warehouseMapper.selectById(id) != null) {
            return;
        }
        BaseWarehouse entity = new BaseWarehouse();
        entity.setId(id);
        entity.setCode(code);
        entity.setName(name);
        entity.setStatus("ENABLED");
        entity.setDeleted(false);
        warehouseMapper.insert(entity);
    }
}
