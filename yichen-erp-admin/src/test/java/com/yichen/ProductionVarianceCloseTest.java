package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.PeriodCloseCheck;
import com.yichen.common.spi.PeriodCloseCheckResult;
import com.yichen.finance.dto.BalanceSheetRow;
import com.yichen.finance.dto.BalanceSheetView;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.service.BalanceSheetService;
import com.yichen.finance.service.FinanceService;
import com.yichen.finance.service.check.ProductionVarianceUnclosedCheck;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.dto.CostVarianceCloseLineView;
import com.yichen.inventory.dto.CostVarianceCloseView;
import com.yichen.inventory.service.CostVarianceCloseService;
import com.yichen.inventory.service.InvCostAdjustService;
import com.yichen.openapi.dto.StockWriteRequest;
import com.yichen.openapi.service.OpenApiWriteService;
import com.yichen.report.dto.ProductionCostAccountView;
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
import java.time.YearMonth;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M87 生产成本差异期末结转（设计见 {@code docs/production-variance-close-design.md} §8 的 17 例）。
 *
 * <p>全部走真实链路：完工入库/出库由开放平台写接口产生，5002 余额由手工凭证造，
 * 结转走 {@link CostVarianceCloseService}（内部逐批调 {@link InvCostAdjustService#adjustByInbound}），
 * 断言查 {@code inv_cost_adjust}、{@code fin_voucher_line}、{@code inv_stock}、资负表与月结报表。
 *
 * <p><b>为什么每个 close 都带 {@code force=true}</b>：M127 给结转加了余额口径闸门，而本类造 5002 余额用的是
 * {@code biz_type=VC_TEST} 的手工凭证——那是「生产上不会出现的来源类型」，闸门按设计正是要拦它。
 * 本类只负责「摊分数学与凭证方向」，口径闸门由 {@code VarianceCloseGateTest} 覆盖，所以这里显式强制。
 */
class ProductionVarianceCloseTest extends PostgresIntegrationTest {

    private static final String APP_KEY = "ak_var_close_test";
    private static final Long MATERIAL = 990401L;
    private static final Long WAREHOUSE = 990402L;
    private static final YearMonth YM = YearMonth.now();
    private static final String PERIOD = YM.toString();
    private static final BigDecimal EPS = new BigDecimal("0.01");
    private static final AtomicLong BIZ_ID = new AtomicLong(990400000L);

    @Autowired private OpenApiWriteService writeService;
    @Autowired private CostVarianceCloseService closeService;
    @Autowired private InvCostAdjustService costAdjustService;
    @Autowired private FinanceService financeService;
    @Autowired private BalanceSheetService balanceSheetService;
    @Autowired private ProductionCostSummaryService summaryService;
    @Autowired private ProductionVarianceUnclosedCheck unclosedCheck;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        warehouse();
        material();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- 分摊方向

    @Test
    @DisplayName("借方余额 100 + 单批在库 1000：目标抬到 1100，凭证借 1405 / 贷 5002，5002 归零")
    void debitBalanceRaisesInStockBatch() {
        inbound("WO-VC-1", "1", "1000");
        debitVariance("100");   // 借 5002 / 贷 5001 造借方余额

        CostVarianceCloseView view = closeService.close(PERIOD, true, "M87 用例：5002 余额由 VC_TEST 手工凭证造");
        assertEquals("APPLIED", view.getStatus());
        assertNotNull(view.getDocNo());
        assertTrue(view.getDocNo().startsWith("CG"), view.getDocNo());
        assertEquals(1, view.getLines().size());

        CostVarianceCloseLineView line = view.getLines().get(0);
        assertEquals(0, new BigDecimal("100").compareTo(line.getShareAmount()), "全额给唯一批次");
        assertEquals(0, new BigDecimal("1100").compareTo(line.getNewTargetAmount()));
        assertEquals(0, new BigDecimal("100").compareTo(view.getStockAmount()), "在库 → 存货");
        assertEquals(0, BigDecimal.ZERO.compareTo(view.getRealizedAmount()), "没有已销部分");

        assertEquals(0, new BigDecimal("1100").compareTo(unitCost("WO-VC-1")), "台账单价 = 1100 / 1");
        Map<String, BigDecimal> lines = adjustVoucherLines(view.getDocNo());
        assertEquals(0, new BigDecimal("100").compareTo(lines.get("1405")), "借 1405 库存商品");
        assertEquals(0, new BigDecimal("-100").compareTo(lines.get("5002")), "贷 5002 生产成本差异");
        assertEquals(0, BigDecimal.ZERO.compareTo(subjectBalance("5002")), "5002 归零");
        assertEquals("APPLIED", jdbc.queryForObject(
                "SELECT status FROM inv_cost_variance_close WHERE doc_no = ?", String.class, view.getDocNo()));
    }

    @Test
    @DisplayName("贷方余额 100 + 单批在库：目标降到 900，凭证借 5002 / 贷 1405")
    void creditBalanceLowersInStockBatch() {
        inbound("WO-VC-2", "1", "1000");
        creditVariance("100");  // 借 5001 / 贷 5002 造贷方余额

        CostVarianceCloseView view = closeService.close(PERIOD, true, "M87 用例：5002 余额由 VC_TEST 手工凭证造");
        assertEquals(0, new BigDecimal("-100").compareTo(view.getBalance()), "余额是贷方 100");
        assertEquals(0, new BigDecimal("900").compareTo(view.getLines().get(0).getNewTargetAmount()));
        assertEquals(0, new BigDecimal("-100").compareTo(view.getLines().get(0).getShareAmount()), "冲减为负");

        Map<String, BigDecimal> lines = adjustVoucherLines(view.getDocNo());
        assertEquals(0, new BigDecimal("100").compareTo(lines.get("5002")), "借 5002 把贷方余额摊掉");
        assertEquals(0, new BigDecimal("-100").compareTo(lines.get("1405")), "贷 1405 减存货");
        assertEquals(0, BigDecimal.ZERO.compareTo(subjectBalance("5002")));
    }

    @Test
    @DisplayName("三批按当前成本比例分摊 100：14.2857 / 42.8571 / 42.8572，Σ 一分不掉")
    void proportionalWithRoundingAbsorbedByLast() {
        inbound("WO-VC-3a", "1", "1000");
        inbound("WO-VC-3b", "1", "3000");
        inbound("WO-VC-3c", "1", "3000");
        debitVariance("100");

        CostVarianceCloseView view = closeService.close(PERIOD, true, "M87 用例：5002 余额由 VC_TEST 手工凭证造");
        Map<String, BigDecimal> byWo = new LinkedHashMap<>();
        view.getLines().forEach(l -> byWo.put(l.getWorkOrderNo(), l.getShareAmount()));
        assertEquals(0, new BigDecimal("14.2857").compareTo(byWo.get("WO-VC-3a")), "100 × 1000/7000");
        assertEquals(0, new BigDecimal("42.8571").compareTo(byWo.get("WO-VC-3b")));
        assertEquals(0, new BigDecimal("42.8572").compareTo(byWo.get("WO-VC-3c")), "最后一条吸收尾差");
        BigDecimal sum = byWo.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        assertEquals(0, new BigDecimal("100").compareTo(sum), "Σ分摊 = 余额");
    }

    // ---------------------------------------------------------------- 在库 / 已销

    @Test
    @DisplayName("批次已全部出库：差额全额进 6401，`realized_qty` 记全部数量")
    void fullyShippedGoesToCogs() {
        inbound("WO-VC-4", "2", "50");
        outbound("SO-VC-4", "2");
        debitVariance("100");

        CostVarianceCloseView view = closeService.close(PERIOD, true, "M87 用例：5002 余额由 VC_TEST 手工凭证造");
        CostVarianceCloseLineView line = view.getLines().get(0);
        assertEquals(0, new BigDecimal("0").compareTo(view.getStockAmount()), "在手 0 → 不进存货");
        assertEquals(0, new BigDecimal("100").compareTo(view.getRealizedAmount()));

        assertAdjust("WO-VC-4", "2", "100");
        assertEquals(0, new BigDecimal("100").compareTo(subjectBalance("6401")), "6401 主营业务成本 100");
        assertEquals(0, BigDecimal.ZERO.compareTo(subjectBalance("5002")));
        assertEquals(0, new BigDecimal("100").compareTo(nz(jdbc.queryForObject(
                "SELECT COALESCE(SUM(cost_amount),0) FROM inv_transaction WHERE biz_no = 'WO-VC-4' "
                        + "AND trans_type = 'MES_IN'", BigDecimal.class))), "入库流水金额不变（重估只改台账价）");
    }

    @Test
    @DisplayName("部分出库 1/4：在库 75 改 1405、已销 25 进 6401，明细两段金额与调整单一致")
    void partialShippedSplitsBothSides() {
        inbound("WO-VC-5", "4", "100");   // 400
        outbound("SO-VC-5", "1");
        debitVariance("100");

        CostVarianceCloseView view = closeService.close(PERIOD, true, "M87 用例：5002 余额由 VC_TEST 手工凭证造");
        CostVarianceCloseLineView line = view.getLines().get(0);
        assertEquals(0, new BigDecimal("75").compareTo(line.getStockAmount()), "3/4 在库");
        assertEquals(0, new BigDecimal("25").compareTo(line.getRealizedAmount()), "1/4 已销");
        assertAdjust("WO-VC-5", "1", "25");
        assertEquals(0, new BigDecimal("25").compareTo(subjectBalance("6401")));
        assertEquals(0, new BigDecimal("475").compareTo(nz(jdbc.queryForObject(
                        "SELECT COALESCE(SUM(cost_amount),0) FROM inv_transaction WHERE biz_no = 'WO-VC-5' "
                                + "AND trans_type IN ('MES_IN','COST_ADJ')", BigDecimal.class))),
                "流水侧只动在手 3 件：400 + 75 = 475；已销 25 走 6401 不落库存流水");
    }

    @Test
    @DisplayName("批次已有 COST_ADJ：分摊起点是当前成本，不抹掉旧重估")
    void existingAdjustKeptAsBase() {
        inbound("WO-VC-6", "2", "100");   // 200
        costAdjustService.adjustByWorkOrder("WO-VC-6", new BigDecimal("300"));  // 上调 100 → 贷 5002 100
        debitVariance("50");                                                    // 借 5002 50 → 净 −50

        CostVarianceCloseView view = closeService.close(PERIOD, true, "M87 用例：5002 余额由 VC_TEST 手工凭证造");
        assertEquals(0, new BigDecimal("-50").compareTo(view.getBalance()), "结转前余额来自重估差额的净额");
        assertEquals(0, new BigDecimal("300").compareTo(view.getLines().get(0).getBaseValue()),
                "起点是「入账 200 + 已生效重估 100」，不是裸 200");
        assertEquals(0, new BigDecimal("250").compareTo(view.getLines().get(0).getNewTargetAmount()));
        assertEquals(0, new BigDecimal("125").compareTo(unitCost("WO-VC-6")), "250 / 2");
        assertEquals(0, BigDecimal.ZERO.compareTo(subjectBalance("5002")), "旧重估没被抹掉，只是差异被摊平");
    }

    // ---------------------------------------------------------------- 校验与幂等

    @Test
    @DisplayName("余额为 0：报 30002，且不落表")
    void zeroBalanceRejected() {
        inbound("WO-VC-7", "1", "1000");
        BusinessException e = assertThrows(BusinessException.class, () -> closeService.close(PERIOD, true, "M87 用例：5002 余额由 VC_TEST 手工凭证造"));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("无余额可结转"), e.getMessage());
        assertEquals(0, count("SELECT count(*) FROM inv_cost_variance_close"));
        assertEquals(0, count("SELECT count(*) FROM inv_cost_variance_close_line"));
    }

    @Test
    @DisplayName("重复结转拒绝并点名单号；反做后可重结")
    void duplicateRejectedAndReclose() {
        inbound("WO-VC-8", "1", "1000");
        debitVariance("100");
        CostVarianceCloseView first = closeService.close(PERIOD, true, "M87 用例：5002 余额由 VC_TEST 手工凭证造");

        BusinessException e = assertThrows(BusinessException.class, () -> closeService.close(PERIOD, true, "M87 用例：5002 余额由 VC_TEST 手工凭证造"));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e.getCode());
        assertTrue(e.getMessage().contains(first.getDocNo()), e.getMessage());

        closeService.rollback(PERIOD);
        CostVarianceCloseView again = closeService.close(PERIOD, true, "M87 用例：5002 余额由 VC_TEST 手工凭证造");
        assertEquals(0, new BigDecimal("100").compareTo(again.getTotalAmount()));
    }

    @Test
    @DisplayName("已关账期间拒绝结转（30004）")
    void closedPeriodRejected() {
        inbound("WO-VC-9", "1", "1000");
        debitVariance("100");
        jdbc.update("INSERT INTO fin_period (id, tenant_id, period, status, version, deleted) "
                + "VALUES (990499, 1, ?, 'CLOSED', 0, FALSE)", PERIOD);

        BusinessException e = assertThrows(BusinessException.class, () -> closeService.close(PERIOD, true, "M87 用例：5002 余额由 VC_TEST 手工凭证造"));
        assertEquals(ErrorCode.PERIOD_CLOSED.getCode(), e.getCode());
    }

    @Test
    @DisplayName("凭证日期 = min(期末, 今天)：当期今天落今天，给上月补结落上月最后一天")
    void voucherDateCappedAtTodayAndPeriodEnd() {
        inbound("WO-VC-10a", "1", "1000");
        debitVariance("100");
        CostVarianceCloseView current = closeService.close(PERIOD, true, "M87 用例：5002 余额由 VC_TEST 手工凭证造");
        assertEquals(LocalDate.now(), current.getVoucherDate(), "当期未结束 → 落今天");

        closeService.rollback(PERIOD);
        // 换到上月：流水时间与凭证日期一起挪
        YearMonth last = YM.minusMonths(1);
        jdbc.update("UPDATE inv_transaction SET trans_time = ? WHERE biz_no = 'WO-VC-10a' AND trans_type = 'MES_IN'",
                last.atEndOfMonth().atTime(10, 0));
        jdbc.update("UPDATE fin_voucher SET voucher_date = ? WHERE biz_type = 'VC_TEST'", last.atEndOfMonth());
        // 重估凭证跟着回上月，重估流水也搬
        jdbc.update("UPDATE inv_transaction SET trans_time = ? WHERE trans_type = 'COST_ADJ'",
                last.atEndOfMonth().atTime(10, 0));
        jdbc.update("UPDATE fin_voucher SET voucher_date = ? WHERE biz_type = 'COST_ADJUST'",
                last.atEndOfMonth());

        CostVarianceCloseView previous = closeService.close(last.toString(), true, "M87 用例：5002 余额由 VC_TEST 手工凭证造");
        assertEquals(last.atEndOfMonth(), previous.getVoucherDate(), "给上月补结落上月最后一天");
        assertEquals(0, new BigDecimal("100").compareTo(previous.getTotalAmount()));
    }

    // ---------------------------------------------------------------- 反做

    @Test
    @DisplayName("反做：5002 复原、各批目标回原值、状态 REVERSED、留下反向重估单")
    void rollbackRestoresEverything() {
        inbound("WO-VC-11", "2", "100");   // 200
        debitVariance("100");
        CostVarianceCloseView closed = closeService.close(PERIOD, true, "M87 用例：5002 余额由 VC_TEST 手工凭证造");
        assertEquals(0, new BigDecimal("150").compareTo(unitCost("WO-VC-11")), "结转后单价 (200 + 100) / 2");

        CostVarianceCloseView rolled = closeService.rollback(PERIOD);
        assertEquals("REVERSED", rolled.getStatus());
        assertEquals("REVERSED", jdbc.queryForObject(
                "SELECT status FROM inv_cost_variance_close WHERE doc_no = ?", String.class, closed.getDocNo()));
        assertEquals(0, new BigDecimal("100").compareTo(unitCost("WO-VC-11")),
                "回到原单价 200/2，实际 " + unitCost("WO-VC-11"));
        assertEquals(0, new BigDecimal("100").compareTo(subjectBalance("5002")), "5002 余额复原（借方 100）");
        assertEquals(2, count("SELECT count(*) FROM inv_cost_adjust WHERE status = 'ADJUSTED'"),
                "重估单留着（结转一张 + 反做一张），历史动作不删");
        assertEquals("REVERSED", jdbc.queryForObject(
                "SELECT status FROM inv_cost_variance_close_line WHERE close_id = "
                        + "(SELECT id FROM inv_cost_variance_close WHERE doc_no = ?)", String.class, closed.getDocNo()));
    }

    @Test
    @DisplayName("部分出库批次反做也要完全复原：已销那半截的反向差额不能丢")
    void rollbackRestoresPartiallyShippedBatch() {
        // 4 件 × 100 = 400，已销 1 件、在库 3 件。结转时 300 走库存、100 走销售成本
        inbound("WO-VC-11b", "4", "100");
        outbound("SO-VC-11b", "1");
        debitVariance("100");
        CostVarianceCloseView closed = closeService.close(PERIOD, true, "M87 用例：5002 余额由 VC_TEST 手工凭证造");
        CostVarianceCloseLineView line = closed.getLines().get(0);
        assertEquals(0, new BigDecimal("75").compareTo(line.getStockAmount()), "3/4 在库");
        assertEquals(0, new BigDecimal("25").compareTo(line.getRealizedAmount()), "1/4 已销");

        closeService.rollback(PERIOD);
        // 反做只有「把手里的 3 件调回去」是错的：已销那 1 件的 25 元也得反向冲回 6401，
        // 否则 5002 只回 75、差 25 永久挂在账上（真机 M87 首次反做缺口 114.16 就是这个）
        assertEquals(0, new BigDecimal("400").compareTo(nz(jdbc.queryForObject(
                        "SELECT COALESCE(SUM(cost_amount),0) FROM inv_transaction WHERE biz_no = 'WO-VC-11b' "
                                + "AND trans_type IN ('MES_IN','COST_ADJ')", BigDecimal.class))),
                "流水回到 400（400 + 75 − 75）");
        assertEquals(0, BigDecimal.ZERO.compareTo(subjectBalance("6401")), "6401 冲回 0（25 − 25）");
        assertEquals(0, new BigDecimal("100").compareTo(subjectBalance("5002")), "5002 借方 100 完整复原");
    }

    @Test
    @DisplayName("M89：批次已全部出库时结转落 COST_REALIZED，反做靠 effectiveAdjustments 认回它")
    void rollbackRestoresFullyShippedRealizedFlow() {
        inbound("WO-VC-11c", "2", "100");   // 200，随后全部出库
        outbound("SO-VC-11c", "2");
        debitVariance("100");

        CostVarianceCloseView closed = closeService.close(PERIOD, true, "M87 用例：5002 余额由 VC_TEST 手工凭证造");
        assertEquals(0, new BigDecimal("0").compareTo(closed.getStockAmount()), "在手 0 → 不进存货");
        assertEquals(0, new BigDecimal("100").compareTo(closed.getRealizedAmount()));
        // 类型必须是 COST_REALIZED：写成 COST_ADJ 会让「流水回放」把它当成存货增加（M89）
        assertEquals(1, count("SELECT count(*) FROM inv_transaction WHERE biz_no = 'WO-VC-11c'"
                + " AND trans_type = 'COST_REALIZED'"), "已发完批次的重估落 COST_REALIZED");
        assertEquals(0, count("SELECT count(*) FROM inv_transaction WHERE biz_no = 'WO-VC-11c'"
                + " AND trans_type = 'COST_ADJ'"), "不能再有 COST_ADJ");
        assertEquals(0, new BigDecimal("100").compareTo(subjectBalance("6401")));

        closeService.rollback(PERIOD);
        // 反做靠 effectiveAdjustments 认「这条入库已调过多少」，漏认 COST_REALIZED 会让 5002 只回 0、
        // 差 100 永久挂在账上
        assertEquals(0, new BigDecimal("100").compareTo(subjectBalance("5002")),
                "5002 借方 100 完整复原，实际 " + subjectBalance("5002"));
        assertEquals(0, BigDecimal.ZERO.compareTo(subjectBalance("6401")), "6401 冲回 0");
        assertEquals(2, count("SELECT count(*) FROM inv_transaction WHERE biz_no = 'WO-VC-11c'"
                + " AND trans_type = 'COST_REALIZED'"), "结转 + 反做各一条，都留痕");
    }

    @Test
    @DisplayName("反做后再结：金额与批次数一致，不叠账")
    void recloseAfterRollbackIsIdempotent() {
        inbound("WO-VC-12a", "1", "1000");
        inbound("WO-VC-12b", "1", "3000");
        debitVariance("400");
        CostVarianceCloseView first = closeService.close(PERIOD, true, "M87 用例：5002 余额由 VC_TEST 手工凭证造");
        closeService.rollback(PERIOD);
        CostVarianceCloseView second = closeService.close(PERIOD, true, "M87 用例：5002 余额由 VC_TEST 手工凭证造");

        assertEquals(0, first.getTotalAmount().compareTo(second.getTotalAmount()));
        assertEquals(first.getLines().size(), second.getLines().size());
        assertEquals(0, BigDecimal.ZERO.compareTo(subjectBalance("5002")), "第二次结转同样归零");
        assertEquals(2, count("SELECT count(*) FROM inv_cost_variance_close WHERE deleted = FALSE"),
                "反做的旧单留痕（REVERSED），同期有两张单但只有一张 APPLIED");
        assertEquals(2, count("SELECT count(*) FROM inv_cost_variance_close_line WHERE status = 'APPLIED'"),
                "新单的两条明细都是 APPLIED");
    }

    // ---------------------------------------------------------------- 水位法（D6）

    @Test
    @DisplayName("|余额| > Σ当前成本：报 30002 并给出可摊上限")
    void overCapRejected() {
        inbound("WO-VC-13", "1", "1000");
        creditVariance("10000");

        BusinessException e = assertThrows(BusinessException.class, () -> closeService.close(PERIOD, true, "M87 用例：5002 余额由 VC_TEST 手工凭证造"));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("超过可分摊上限"), e.getMessage());
        assertEquals(0, count("SELECT count(*) FROM inv_cost_variance_close"), "失败不落表");
    }

    @Test
    @DisplayName("触顶批次顺延：10/10/1000 摊 1019.9995 → 9.9999 / 9.9999 / 999.9997，前两批目标压到 0.0001")
    void capTouchedSpillsToNextBatch() {
        inbound("WO-VC-14a", "1", "10");
        inbound("WO-VC-14b", "1", "10");
        inbound("WO-VC-14c", "1", "1000");
        creditVariance("1019.9995");

        CostVarianceCloseView view = closeService.close(PERIOD, true, "M87 用例：5002 余额由 VC_TEST 手工凭证造");
        Map<String, BigDecimal> byWo = new LinkedHashMap<>();
        view.getLines().forEach(l -> byWo.put(l.getWorkOrderNo(), l.getShareAmount()));
        assertEquals(0, new BigDecimal("-9.9999").compareTo(byWo.get("WO-VC-14a")), "触顶：只减到 0.0001");
        assertEquals(0, new BigDecimal("-9.9999").compareTo(byWo.get("WO-VC-14b")));
        assertEquals(0, new BigDecimal("-999.9997").compareTo(byWo.get("WO-VC-14c")), "剩余全部顺延给它");
        BigDecimal sum = byWo.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        assertEquals(0, new BigDecimal("-1019.9995").compareTo(sum), "Σ = 余额");
        assertEquals(0, new BigDecimal("0.0001").compareTo(unitCost("WO-VC-14a")), "目标压到 0.0001，不是 0");
        assertEquals(0, BigDecimal.ZERO.compareTo(subjectBalance("5002")));
    }

    // ---------------------------------------------------------------- 会计恒等式

    @Test
    @DisplayName("结转后 5002 = 0，且资负表存货合计变化 = −sign(B) × 已销分摊额")
    void balanceSheetInventoryMovesByRealizedOnly() {
        inbound("WO-VC-15", "4", "100");   // 400
        outbound("SO-VC-15", "1");         // 在手 3
        creditVariance("100");             // B = −100（贷方）
        BigDecimal before = inventoryOfBalanceSheet();

        CostVarianceCloseView view = closeService.close(PERIOD, true, "M87 用例：5002 余额由 VC_TEST 手工凭证造");
        BigDecimal after = inventoryOfBalanceSheet();

        assertEquals(0, view.getRealizedAmount().compareTo(new BigDecimal("-25")),
                "1/4 已销：贷方余额 → 已销差额也是负（贷 6401 25）");
        assertEquals(0, BigDecimal.ZERO.compareTo(subjectBalance("5002")), "5002 恒为 0");
        // B < 0：存货行 = 1405 + 5002(负) → 结转把 5002 抹平、1405 减 75，净 +25（已销部分）
        assertEquals(0, new BigDecimal("25").compareTo(after.subtract(before)),
                "存货合计变化 = −sign(B) × realizedAmount = 25，实际 " + after.subtract(before));
    }

    @Test
    @DisplayName("关账检查：结转前 WARN、结转后 PASS；上期残额（本期无业务）也能用累计口径报出来")
    void unclosedCheckWarnsThenPassesAndSeesPriorPeriod() {
        inbound("WO-VC-16", "1", "1000");
        // 上月末的残额：本期没有任何业务，本期发生额口径看不见它
        voucher("VC_TEST_PRIOR", "5002", "5001", new BigDecimal("100"), YM.minusMonths(1).atEndOfMonth());
        PeriodCloseCheckResult prior = check();
        assertTrue(!prior.isPassed(), "上期残额也要报出来（累计口径）");
        assertTrue(prior.getSummary().contains("累计余额"), prior.getSummary());
        assertEquals(0, new BigDecimal("100").compareTo(prior.getAmount()));
        assertEquals(PeriodCloseCheck.Severity.WARN, unclosedCheck.severity(), "WARN 允许填原因放行");
        assertEquals(86, unclosedCheck.order());

        closeService.close(PERIOD, true, "M87 用例：5002 余额由 VC_TEST 手工凭证造");
        assertTrue(check().isPassed(), "结转后 5002 归零，检查通过");
    }

    @Test
    @DisplayName("月结报表认结转额：结转后 5002 行 actual=0 / closedAmount=−B / diff 与结转前一致")
    void summaryAcceptsClosedAmount() {
        inbound("WO-VC-17", "2", "100");
        outbound("SO-VC-17", "2");
        creditVariance("100");

        ProductionCostAccountView beforeRow = varianceRow(summaryService.summary(PERIOD));
        assertEquals(0, new BigDecimal("-100").compareTo(beforeRow.getActualAmount()), "结转前实记 = 贷方 100");
        assertEquals(0, BigDecimal.ZERO.compareTo(beforeRow.getClosedAmount()), "还没结转");

        closeService.close(PERIOD, true, "M87 用例：5002 余额由 VC_TEST 手工凭证造");

        ProductionCostAccountView afterRow = varianceRow(summaryService.summary(PERIOD));
        assertEquals(0, BigDecimal.ZERO.compareTo(afterRow.getActualAmount()), "结转后实记归零");
        assertEquals(0, new BigDecimal("100").compareTo(afterRow.getClosedAmount()),
                "已结转净额 = −balance_amount = +100");
        assertEquals(0, beforeRow.getDiff().compareTo(afterRow.getDiff()),
                "diff 结转前后一字不差：before " + beforeRow.getDiff() + "（should " + beforeRow.getShouldAmount()
                        + " / actual " + beforeRow.getActualAmount() + " / closed " + beforeRow.getClosedAmount()
                        + "），after " + afterRow.getDiff() + "（should " + afterRow.getShouldAmount()
                        + " / actual " + afterRow.getActualAmount() + " / closed " + afterRow.getClosedAmount() + "）");
    }

    // ---------------------------------------------------------------- 辅助

    private PeriodCloseCheckResult check() {
        return unclosedCheck.check(PERIOD, YM.atDay(1), YM.plusMonths(1).atDay(1));
    }

    private ProductionCostAccountView varianceRow(ProductionCostSummaryView view) {
        return view.getAccounts().stream()
                .filter(a -> "5002".equals(a.getSubjectCode()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("月结报表里没有 5002 行"));
    }

    private BigDecimal inventoryOfBalanceSheet() {
        BalanceSheetView sheet = balanceSheetService.build(LocalDate.now());
        assertEquals(0, BigDecimal.ZERO.compareTo(sheet.getDiff()), "资负表必须平衡，实际差 " + sheet.getDiff());
        return sheet.getRows().stream()
                .filter(r -> "存货".equals(r.getName()))
                .map(BalanceSheetRow::getEndAmount)
                .findFirst()
                .orElseThrow(() -> new AssertionError("资负表没有存货行"));
    }

    /** 造借方余额：借 5002 / 贷 5001 */
    private void debitVariance(String amount) {
        voucher("VC_TEST", "5002", "5001", new BigDecimal(amount), LocalDate.now());
    }

    /** 造贷方余额：借 5001 / 贷 5002 */
    private void creditVariance(String amount) {
        voucher("VC_TEST", "5001", "5002", new BigDecimal(amount), LocalDate.now());
    }

    private void voucher(String bizType, String debitCode, String creditCode, BigDecimal amount, LocalDate date) {
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(bizType);
        req.setBizId(BIZ_ID.incrementAndGet());
        req.setVoucherDate(date);
        VoucherPostRequest.Line d = new VoucherPostRequest.Line();
        d.setSubjectCode(debitCode);
        d.setDebitAmount(amount);
        d.setSummary("M87 测试借");
        VoucherPostRequest.Line c = new VoucherPostRequest.Line();
        c.setSubjectCode(creditCode);
        c.setCreditAmount(amount);
        c.setSummary("M87 测试贷");
        req.setLines(List.of(d, c));
        financeService.post(req);
    }

    private void inbound(String workOrderNo, String qty, String price) {
        StockWriteRequest req = new StockWriteRequest();
        req.setIdempotencyKey("idem-" + workOrderNo);
        req.setMaterialId(MATERIAL);
        req.setWarehouseId(WAREHOUSE);
        req.setQuantity(new BigDecimal(qty));
        req.setPrice(new BigDecimal(price));
        req.setExternalNo(workOrderNo);
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND, req, "h-" + workOrderNo);
    }

    private void outbound(String externalNo, String qty) {
        StockWriteRequest req = new StockWriteRequest();
        req.setIdempotencyKey("idem-" + externalNo);
        req.setMaterialId(MATERIAL);
        req.setWarehouseId(WAREHOUSE);
        req.setQuantity(new BigDecimal(qty));
        req.setExternalNo(externalNo);
        writeService.write(APP_KEY, OpenApiWriteService.API_OUTBOUND, req, "h-" + externalNo);
    }

    /** 该工单的台账单价 = (入库 + 重估) ÷ 入库数量 */
    private BigDecimal unitCost(String workOrderNo) {
        BigDecimal amount = jdbc.queryForObject(
                "SELECT COALESCE(SUM(cost_amount), 0) FROM inv_transaction WHERE biz_no = ? "
                        + "AND trans_type IN ('MES_IN', 'COST_ADJ')", BigDecimal.class, workOrderNo);
        BigDecimal qty = jdbc.queryForObject(
                "SELECT COALESCE(SUM(quantity), 0) FROM inv_transaction WHERE biz_no = ? AND trans_type = 'MES_IN'",
                BigDecimal.class, workOrderNo);
        return nz(amount).divide(qty, 4, java.math.RoundingMode.HALF_UP);
    }

    /** 断言该工单最新的重估单：已实现数量与已实现差额 */
    private void assertAdjust(String workOrderNo, String realizedQty, String realizedDiff) {
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT realized_qty, realized_diff_amount FROM inv_cost_adjust WHERE work_order_no = ? "
                        + "ORDER BY id DESC LIMIT 1", workOrderNo);
        assertEquals(0, new BigDecimal(realizedQty).compareTo((BigDecimal) row.get("realized_qty")),
                "已实现数量");
        assertEquals(0, new BigDecimal(realizedDiff).compareTo((BigDecimal) row.get("realized_diff_amount")),
                "已实现差额");
    }

    /** 本结转单所有重估凭证的分录汇总（科目 → 借为正、贷为负） */
    private Map<String, BigDecimal> adjustVoucherLines(String closeDocNo) {
        Map<String, BigDecimal> map = new LinkedHashMap<>();
        jdbc.query("SELECT l.subject_code, SUM(COALESCE(l.debit_amount,0) - COALESCE(l.credit_amount,0)) AS net "
                        + "FROM fin_voucher_line l JOIN fin_voucher v ON v.id = l.voucher_id "
                        + "WHERE v.biz_type = 'COST_ADJUST' AND v.status = 'POSTED' AND v.biz_id IN ("
                        + "  SELECT a.id FROM inv_cost_adjust a "
                        + "  JOIN inv_cost_variance_close_line cl ON cl.adjust_doc_no = a.doc_no "
                        + "  JOIN inv_cost_variance_close c ON c.id = cl.close_id WHERE c.doc_no = ?) "
                        + "GROUP BY l.subject_code",
                (java.sql.ResultSet rs, int rowNum) -> {
                    map.put(rs.getString("subject_code"), rs.getBigDecimal("net"));
                    return null;
                }, closeDocNo);
        return map;
    }

    /** 某科目累计余额（借 − 贷，POSTED，不排除任何 bizType） */
    private BigDecimal subjectBalance(String code) {
        BigDecimal v = jdbc.queryForObject(
                "SELECT COALESCE(SUM(COALESCE(l.debit_amount,0) - COALESCE(l.credit_amount,0)),0) "
                        + "FROM fin_voucher_line l JOIN fin_voucher v ON v.id = l.voucher_id "
                        + "WHERE v.status = 'POSTED' AND l.subject_code = ?", BigDecimal.class, code);
        return nz(v);
    }

    private int count(String sql) {
        Integer n = jdbc.queryForObject(sql, Integer.class);
        return n == null ? 0 : n;
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private void material() {
        if (materialMapper.selectById(MATERIAL) != null) {
            return;
        }
        BaseMaterial entity = new BaseMaterial();
        entity.setId(MATERIAL);
        entity.setCode("VC-FG");
        entity.setName("差异结转成品");
        entity.setUnit("PCS");
        entity.setStatus("ENABLED");
        entity.setDeleted(false);
        materialMapper.insert(entity);
    }

    private void warehouse() {
        if (warehouseMapper.selectById(WAREHOUSE) != null) {
            return;
        }
        BaseWarehouse entity = new BaseWarehouse();
        entity.setId(WAREHOUSE);
        entity.setCode("VC-WH");
        entity.setName("差异结转仓");
        entity.setStatus("ENABLED");
        entity.setDeleted(false);
        warehouseMapper.insert(entity);
    }
}
