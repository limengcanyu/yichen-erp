package com.yichen;

import com.yichen.finance.dto.BalanceSheetRow;
import com.yichen.finance.dto.BalanceSheetView;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.mapper.FinVoucherMapper;
import com.yichen.finance.service.BalanceSheetService;
import com.yichen.finance.service.FinanceService;
import com.yichen.framework.config.TenantContext;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M35-A 资产负债表（设计见 docs/balance-sheet-design.md）。
 *
 * <p>两条关键口径：① 合计行按「整类科目求和」而不是明细行相加；② 未结转的损益必须并入「本年利润」行。
 * 只要科目 category 配好，资产 = 负债 + 所有者权益 恒成立（diff = 0）。
 */
class BalanceSheetTest extends PostgresIntegrationTest {

    private static final LocalDate AS_OF = LocalDate.of(2026, 12, 31);
    private static final AtomicLong BIZ_ID = new AtomicLong(990000L);

    @Autowired private BalanceSheetService balanceSheetService;
    @Autowired private FinanceService financeService;
    @Autowired private FinVoucherMapper voucherMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
    }

    // ------------------------------------------------------------ 1 空账套

    @Test
    @DisplayName("空账套：结构完整、金额全 0、平衡")
    void emptyLedgerStillReturnsStructure() {
        BalanceSheetView view = balanceSheetService.build(AS_OF);

        assertEquals(AS_OF, view.getDate());
        assertEquals(LocalDate.of(2025, 12, 31), view.getBeginDate());
        assertTrue(view.getBalanced());
        assertEquals(0, BigDecimal.ZERO.compareTo(view.getDiff()));

        // M53 后：资产 11 明细（流动 7 + 非流动 4）+ 2 小计 + 1 合计 = 14；负债 9 明细（流动 7 + 非流动 2）+ 2 小计 + 1 合计 = 12；
        // 权益 5 明细 + 1 合计 = 6；再加「负债和权益合计」1 → 33
        assertEquals(33, view.getRows().size(), "行结构变了要同步这里，并确认前端分组仍正确");
        for (BalanceSheetRow row : view.getRows()) {
            assertEquals(0, BigDecimal.ZERO.compareTo(row.getEndAmount()), row.getName());
            assertEquals(0, BigDecimal.ZERO.compareTo(row.getBeginAmount()), row.getName());
        }
        assertTrue(view.getUnmapped().isEmpty());
    }

    // ------------------------------------------------------------ 2 期初 + 业务：恒等式

    @Test
    @DisplayName("资产 = 负债 + 所有者权益：期初 28000 + 一笔收入 1000")
    void assetsEqualLiabilitiesPlusEquity() {
        // 期初：1002 借 20000 / 1122 借 8000 / 2202 贷 28000
        post(LocalDate.of(2026, 11, 30), "1002", "2202", "20000");
        post(LocalDate.of(2026, 11, 30), "1122", "2202", "8000");
        // 业务：借 1122 / 贷 6001 1000
        post(LocalDate.of(2026, 12, 10), "1122", "6001", "1000");

        BalanceSheetView view = balanceSheetService.build(AS_OF);

        assertTrue(view.getBalanced(), "diff=" + view.getDiff());
        assertEquals(0, new BigDecimal("29000").compareTo(view.getTotalAssets()));
        assertEquals(0, new BigDecimal("28000").compareTo(view.getTotalLiabilities()));
        assertEquals(0, new BigDecimal("1000").compareTo(view.getTotalEquity()));
        assertEquals(0, new BigDecimal("29000").compareTo(view.getTotalLiabEquity()));
        assertEquals(0, new BigDecimal("20000").compareTo(amount(view, "货币资金")));
        assertEquals(0, new BigDecimal("9000").compareTo(amount(view, "应收账款")));
        assertEquals(0, new BigDecimal("28000").compareTo(amount(view, "应付账款")));
    }

    // ------------------------------------------------------------ 3 未结转损益并入本年利润

    @Test
    @DisplayName("未结转损益并入「本年利润」行：6001 贷 1000 → 本年利润 1000 且报表平")
    void unrealizedProfitFoldIntoYearProfit() {
        post(LocalDate.of(2026, 12, 10), "1122", "6001", "1000");

        BalanceSheetView view = balanceSheetService.build(AS_OF);

        assertEquals(0, new BigDecimal("1000").compareTo(amount(view, "本年利润")));
        assertEquals(0, new BigDecimal("1000").compareTo(view.getTotalEquity()));
        assertTrue(view.getBalanced(), "diff=" + view.getDiff());
    }

    // ------------------------------------------------------------ 4 已结转不重复计算

    @Test
    @DisplayName("结转后不重复计算：6001 1000 + 结转（借 6001 贷 4103）→ 本年利润仍 1000")
    void afterClosingNoDoubleCount() {
        post(LocalDate.of(2026, 12, 10), "1122", "6001", "1000");
        // 结转：借 6001 1000 / 贷 4103 1000
        post(LocalDate.of(2026, 12, 31), "6001", "4103", "1000");

        BalanceSheetView view = balanceSheetService.build(AS_OF);

        assertEquals(0, new BigDecimal("1000").compareTo(amount(view, "本年利润")), "结转后不能变成 2000");
        assertEquals(0, new BigDecimal("1000").compareTo(view.getTotalEquity()));
        assertTrue(view.getBalanced(), "diff=" + view.getDiff());
    }

    // ------------------------------------------------------------ 5 年初列

    @Test
    @DisplayName("年初列只含上年度凭证：2025-12-31 的 500 进年初列，2026-01-02 的 300 只进期末列")
    void beginColumnOnlyLastYear() {
        post(LocalDate.of(2025, 12, 31), "1002", "4001", "500");
        post(LocalDate.of(2026, 1, 2), "1002", "4001", "300");

        BalanceSheetView view = balanceSheetService.build(AS_OF);

        BalanceSheetRow cash = row(view, "货币资金");
        assertEquals(0, new BigDecimal("800").compareTo(cash.getEndAmount()));
        assertEquals(0, new BigDecimal("500").compareTo(cash.getBeginAmount()));
        BalanceSheetRow capital = row(view, "实收资本");
        assertEquals(0, new BigDecimal("800").compareTo(capital.getEndAmount()));
        assertEquals(0, new BigDecimal("500").compareTo(capital.getBeginAmount()));
    }

    // ------------------------------------------------------------ 6 余额方向

    @Test
    @DisplayName("余额方向：负债贷方 500 显示 500；资产出现贷方余额显示负数")
    void balanceDirection() {
        post(LocalDate.of(2026, 12, 10), "1122", "2202", "500");
        // 让应收出现贷方余额：借 2202 / 贷 1122 1200 → 1122 净贷 700
        post(LocalDate.of(2026, 12, 20), "2202", "1122", "1200");

        BalanceSheetView view = balanceSheetService.build(AS_OF);

        assertEquals(0, new BigDecimal("-700").compareTo(amount(view, "应收账款")), "应收贷方余额要显示为负数");
        assertEquals(0, new BigDecimal("-700").compareTo(amount(view, "应付账款")), "应付借方余额要显示为负数");
        assertTrue(view.getBalanced(), "diff=" + view.getDiff());
    }

    // ------------------------------------------------------------ 7 0 余额行仍返回

    @Test
    @DisplayName("未发生的科目行照常返回（实收资本 0）")
    void zeroRowsStillPresent() {
        post(LocalDate.of(2026, 12, 10), "1122", "6001", "100");

        BalanceSheetView view = balanceSheetService.build(AS_OF);

        BalanceSheetRow capital = row(view, "实收资本");
        assertEquals(0, BigDecimal.ZERO.compareTo(capital.getEndAmount()));
        assertNotNull(capital.getBeginAmount());
        assertEquals("4001", capital.getCodes());
    }

    // ------------------------------------------------------------ 8 VOID 凭证不计入

    @Test
    @DisplayName("作废（VOID）凭证不计入：冲销后报表回到未记账状态")
    void voidVoucherExcluded() {
        post(LocalDate.of(2026, 12, 10), "1122", "6001", "1000");
        assertEquals(0, new BigDecimal("1000").compareTo(balanceSheetService.build(AS_OF).getTotalAssets()));

        FinVoucher voucher = voucherMapper.selectList(null).stream()
                .filter(v -> "POSTED".equals(v.getStatus()))
                .reduce((a, b) -> b)
                .orElseThrow();
        financeService.voidVoucher(voucher.getId());

        BalanceSheetView view = balanceSheetService.build(AS_OF);
        assertEquals(0, BigDecimal.ZERO.compareTo(view.getTotalAssets()));
        assertTrue(view.getBalanced());
        assertEquals(0, BigDecimal.ZERO.compareTo(amount(view, "本年利润")));
    }

    // ------------------------------------------------------------ helpers

    private BalanceSheetRow row(BalanceSheetView view, String name) {
        return view.getRows().stream().filter(r -> name.equals(r.getName())).findFirst()
                .orElseThrow(() -> new AssertionError("报表缺少行 " + name));
    }

    private BigDecimal amount(BalanceSheetView view, String name) {
        return row(view, name).getEndAmount();
    }

    private void post(LocalDate date, String debitCode, String creditCode, String amount) {
        BigDecimal amt = new BigDecimal(amount);
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType("BALANCE_SHEET_TEST");
        req.setBizId(BIZ_ID.incrementAndGet());
        req.setVoucherDate(date);
        VoucherPostRequest.Line d = new VoucherPostRequest.Line();
        d.setSubjectCode(debitCode);
        d.setDebitAmount(amt);
        d.setSummary("测试借");
        VoucherPostRequest.Line c = new VoucherPostRequest.Line();
        c.setSubjectCode(creditCode);
        c.setCreditAmount(amt);
        c.setSummary("测试贷");
        req.setLines(List.of(d, c));
        financeService.post(req);
    }
}
