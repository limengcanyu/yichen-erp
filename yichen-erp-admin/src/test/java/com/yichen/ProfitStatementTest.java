package com.yichen;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.finance.dto.BalanceSheetView;
import com.yichen.finance.dto.ProfitStatementRow;
import com.yichen.finance.dto.ProfitStatementView;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinAccount;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.entity.FinVoucherLine;
import com.yichen.finance.mapper.FinAccountMapper;
import com.yichen.finance.mapper.FinVoucherLineMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import com.yichen.finance.service.BalanceSheetService;
import com.yichen.finance.service.FinanceService;
import com.yichen.finance.service.ProfitStatementService;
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
 * M51 利润表（设计见 docs/profit-statement-design.md）。
 *
 * <p>七条口径锁在这里：
 * <ol>
 *   <li>期间发生额，不是余额——所以必须排除 {@code PERIOD_CLOSING} 结转凭证（否则结转一次全归零）</li>
 *   <li>本期与本年累计是两个独立区间</li>
 *   <li>收入取贷方净额、费用取借方净额，红字冲销天然扣减</li>
 *   <li>三个小计由行项目加总得出</li>
 *   <li>损益类判据是「编码 6 开头」，5001/5002 生产成本是存货不是损益</li>
 *   <li>未映射科目合并成一行、计入营业利润，且净利润仍等于全部损益净额</li>
 *   <li>结转后净利润（累计）等于 4103 本年贷方净额</li>
 * </ol>
 */
class ProfitStatementTest extends PostgresIntegrationTest {

    private static final LocalDate FROM = LocalDate.of(2026, 12, 1);
    private static final LocalDate TO = LocalDate.of(2026, 12, 20);
    private static final AtomicLong BIZ_ID = new AtomicLong(970000L);

    /** 只在测试里存在的损益科目，用来验证「未映射」兜底 */
    private static final String UNMAPPED_CODE = "6999";

    @Autowired private ProfitStatementService profitStatementService;
    @Autowired private BalanceSheetService balanceSheetService;
    @Autowired private FinanceService financeService;
    @Autowired private FinAccountMapper accountMapper;
    @Autowired private FinVoucherMapper voucherMapper;
    @Autowired private FinVoucherLineMapper voucherLineMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
    }

    // ------------------------------------------------------------ 1 空期间

    @Test
    @DisplayName("空期间：21 行结构完整、金额全 0、比率为 null、无未映射")
    void emptyPeriodReturnsStructure() {
        ProfitStatementView view = profitStatementService.build(FROM, TO);

        assertEquals(FROM, view.getFrom());
        assertEquals(TO, view.getTo());
        assertEquals(LocalDate.of(2026, 1, 1), view.getYearStart());
        assertEquals(21, view.getRows().size(), "利润表行数固定 21 行");
        for (ProfitStatementRow row : view.getRows()) {
            assertEquals(0, BigDecimal.ZERO.compareTo(row.getCurrent()), row.getName());
            assertEquals(0, BigDecimal.ZERO.compareTo(row.getYtd()), row.getName());
        }
        // 分母为 0 时比率是 null，不是 0
        assertNull(view.getMetrics().getGrossMargin());
        assertNull(view.getMetrics().getNetMargin());
        assertTrue(view.getUnmapped().isEmpty());
        assertTrue(view.isBalanced());
    }

    // ------------------------------------------------------------ 2 毛利

    @Test
    @DisplayName("收入 1000 − 成本 600 = 毛利 400、毛利率 40.00")
    void revenueMinusCostGivesGrossProfit() {
        post(LocalDate.of(2026, 12, 10), "1122", "6001", "1000");
        post(LocalDate.of(2026, 12, 10), "6401", "1405", "600");

        ProfitStatementView view = profitStatementService.build(FROM, TO);

        assertEquals(0, new BigDecimal("1000").compareTo(cur(view, "REVENUE")));
        assertEquals(0, new BigDecimal("600").compareTo(cur(view, "COST")));
        assertEquals(0, new BigDecimal("400").compareTo(cur(view, "OPERATING_PROFIT")));
        assertEquals(0, new BigDecimal("40.00").compareTo(view.getMetrics().getGrossMargin()));
        assertEquals(0, new BigDecimal("40.00").compareTo(view.getMetrics().getNetMargin()));
    }

    // ------------------------------------------------------------ 3 费用进营业利润

    @Test
    @DisplayName("管理费用 100 进营业利润：毛利 400 → 营业利润 300")
    void adminExpenseReducesOperatingProfit() {
        post(LocalDate.of(2026, 12, 10), "1122", "6001", "1000");
        post(LocalDate.of(2026, 12, 10), "6401", "1405", "600");
        post(LocalDate.of(2026, 12, 11), "6602", "1002", "100");

        ProfitStatementView view = profitStatementService.build(FROM, TO);

        assertEquals(0, new BigDecimal("100").compareTo(cur(view, "ADMIN")));
        assertEquals(0, new BigDecimal("300").compareTo(cur(view, "OPERATING_PROFIT")));
        assertEquals(0, new BigDecimal("300").compareTo(cur(view, "NET_PROFIT")), "无所得税时净利润 = 营业利润");
    }

    // ------------------------------------------------------------ 4 营业外支出

    @Test
    @DisplayName("营业外支出 50：营业利润 300 → 利润总额 250 → 净利润 250")
    void nonOperatingExpenseGivesTotalProfit() {
        post(LocalDate.of(2026, 12, 10), "1122", "6001", "1000");
        post(LocalDate.of(2026, 12, 10), "6401", "1405", "600");
        post(LocalDate.of(2026, 12, 11), "6602", "1002", "100");
        post(LocalDate.of(2026, 12, 12), "6711", "1602", "50");

        ProfitStatementView view = profitStatementService.build(FROM, TO);

        assertEquals(0, new BigDecimal("300").compareTo(cur(view, "OPERATING_PROFIT")), "营业外支出不影响营业利润");
        assertEquals(0, new BigDecimal("250").compareTo(cur(view, "TOTAL_PROFIT")));
        assertEquals(0, new BigDecimal("250").compareTo(cur(view, "NET_PROFIT")));
    }

    // ------------------------------------------------------------ 5 两列口径

    @Test
    @DisplayName("本期与本年累计是两个区间：11 月 500 + 12 月 1000 → 本期 1000、累计 1500")
    void currentAndYtdUseDifferentRanges() {
        post(LocalDate.of(2026, 11, 15), "1122", "6001", "500");
        post(LocalDate.of(2026, 12, 10), "1122", "6001", "1000");

        ProfitStatementView view = profitStatementService.build(FROM, TO);

        assertEquals(0, new BigDecimal("1000").compareTo(cur(view, "REVENUE")));
        assertEquals(0, new BigDecimal("1500").compareTo(view.getRows().stream()
                .filter(r -> "REVENUE".equals(r.getKey())).findFirst().orElseThrow().getYtd()));
    }

    // ------------------------------------------------------------ 6 结转前后不变（最关键）

    @Test
    @DisplayName("结转前后逐行数值相等：排除 PERIOD_CLOSING 才成立")
    void closingVoucherExcludedAndValuesStable() {
        post(LocalDate.of(2026, 12, 10), "1122", "6001", "1000");
        post(LocalDate.of(2026, 12, 10), "6401", "1405", "600");
        post(LocalDate.of(2026, 12, 11), "6602", "1002", "100");

        ProfitStatementView before = profitStatementService.build(FROM, TO);
        assertEquals(0, new BigDecimal("300").compareTo(cur(before, "NET_PROFIT")));

        // 期末结转：把 6001/6401/6602 的余额转进 4103（三张凭证，bizType = PERIOD_CLOSING）
        postClosing(LocalDate.of(2026, 12, 20), "6001", "4103", "1000");
        postClosing(LocalDate.of(2026, 12, 20), "4103", "6401", "600");
        postClosing(LocalDate.of(2026, 12, 20), "4103", "6602", "100");

        ProfitStatementView after = profitStatementService.build(FROM, TO);

        assertEquals(before.getRows().size(), after.getRows().size());
        for (int i = 0; i < before.getRows().size(); i++) {
            ProfitStatementRow b = before.getRows().get(i);
            ProfitStatementRow a = after.getRows().get(i);
            assertEquals(0, b.getCurrent().compareTo(a.getCurrent()), "结转后「" + b.getName() + "」本期变了");
            assertEquals(0, b.getYtd().compareTo(a.getYtd()), "结转后「" + b.getName() + "」累计变了");
        }
        assertEquals(0, new BigDecimal("300").compareTo(cur(after, "NET_PROFIT")), "结转后净利润不能归零");
    }

    // ------------------------------------------------------------ 7 红字冲销

    @Test
    @DisplayName("红字冲销按净额扣减：贷 1000 + 借 300 → 收入 700")
    void redLetterReducesRevenue() {
        post(LocalDate.of(2026, 12, 10), "1122", "6001", "1000");
        post(LocalDate.of(2026, 12, 12), "6001", "1122", "300");

        ProfitStatementView view = profitStatementService.build(FROM, TO);

        assertEquals(0, new BigDecimal("700").compareTo(cur(view, "REVENUE")));
        assertEquals(0, new BigDecimal("700").compareTo(view.getMetrics().getRevenue()));
    }

    // ------------------------------------------------------------ 8 主营 + 其他业务

    @Test
    @DisplayName("其他业务收入/成本并入营业收入与营业成本，且「其中」两行各自正确")
    void otherBusinessRevenueAndCostRollUp() {
        post(LocalDate.of(2026, 12, 10), "1122", "6001", "1000");
        post(LocalDate.of(2026, 12, 10), "1122", "6051", "200");
        post(LocalDate.of(2026, 12, 10), "6401", "1405", "600");
        post(LocalDate.of(2026, 12, 10), "6402", "1405", "100");

        ProfitStatementView view = profitStatementService.build(FROM, TO);

        assertEquals(0, new BigDecimal("1200").compareTo(cur(view, "REVENUE")));
        assertEquals(0, new BigDecimal("1000").compareTo(cur(view, "REVENUE_MAIN")));
        assertEquals(0, new BigDecimal("200").compareTo(cur(view, "REVENUE_OTHER")));
        assertEquals(0, new BigDecimal("700").compareTo(cur(view, "COST")));
        assertEquals(0, new BigDecimal("600").compareTo(cur(view, "COST_MAIN")));
        assertEquals(0, new BigDecimal("100").compareTo(cur(view, "COST_OTHER")));
        // 毛利 = 1200 − 700 = 500
        assertEquals(0, new BigDecimal("500").compareTo(cur(view, "OPERATING_PROFIT")));
    }

    // ------------------------------------------------------------ 9 未映射兜底

    @Test
    @DisplayName("未映射损益科目：合并成一行、计入营业利润、balanced=false，且明细金额按方向为正")
    void unmappedSubjectFoldedIntoOperatingProfit() {
        ensureUnmappedAccount();
        post(LocalDate.of(2026, 12, 10), "1122", "6001", "1000");
        post(LocalDate.of(2026, 12, 11), UNMAPPED_CODE, "1002", "500");

        ProfitStatementView view = profitStatementService.build(FROM, TO);

        assertFalse(view.isBalanced(), "有未映射科目时 balanced 必须是 false");
        assertEquals(1, view.getUnmapped().size());
        assertEquals(UNMAPPED_CODE, view.getUnmapped().get(0).getSubjectCode());
        assertEquals(0, new BigDecimal("500").compareTo(view.getUnmapped().get(0).getCurrent()));
        // 「其他损益（未映射）」行存的是对利润的贡献：费用 500 → −500
        assertEquals(0, new BigDecimal("-500").compareTo(cur(view, "UNMAPPED")));
        // 营业利润 = 1000 − 500 = 500；净利润同样是 500（没有漏算）
        assertEquals(0, new BigDecimal("500").compareTo(cur(view, "OPERATING_PROFIT")));
        assertEquals(0, new BigDecimal("500").compareTo(cur(view, "NET_PROFIT")));
    }

    // ------------------------------------------------------------ 10 小计 = 明细加总

    @Test
    @DisplayName("小计由明细加总：营业利润/利润总额/净利润逐项对得上")
    void subtotalsEqualLineItems() {
        post(LocalDate.of(2026, 12, 10), "1122", "6001", "1000");
        post(LocalDate.of(2026, 12, 10), "6401", "1405", "600");
        post(LocalDate.of(2026, 12, 10), "6403", "1002", "10");
        post(LocalDate.of(2026, 12, 10), "6601", "1002", "20");
        post(LocalDate.of(2026, 12, 10), "6602", "1002", "30");
        post(LocalDate.of(2026, 12, 10), "6603", "1002", "40");
        post(LocalDate.of(2026, 12, 10), "6604", "1002", "50");
        post(LocalDate.of(2026, 12, 10), "1002", "6117", "70");
        post(LocalDate.of(2026, 12, 10), "1002", "6111", "80");
        post(LocalDate.of(2026, 12, 10), "1002", "6301", "60");
        post(LocalDate.of(2026, 12, 10), "6711", "1002", "15");
        post(LocalDate.of(2026, 12, 10), "6801", "1002", "25");

        ProfitStatementView view = profitStatementService.build(FROM, TO);

        BigDecimal expectedOperating = new BigDecimal("1000")
                .subtract(new BigDecimal("600"))
                .subtract(new BigDecimal("10"))
                .subtract(new BigDecimal("20"))
                .subtract(new BigDecimal("30"))
                .subtract(new BigDecimal("40"))
                .subtract(new BigDecimal("50"))
                .add(new BigDecimal("70"))
                .add(new BigDecimal("80"));
        BigDecimal expectedTotal = expectedOperating.add(new BigDecimal("60")).subtract(new BigDecimal("15"));
        BigDecimal expectedNet = expectedTotal.subtract(new BigDecimal("25"));

        assertEquals(0, expectedOperating.compareTo(cur(view, "OPERATING_PROFIT")),
                "营业利润 " + cur(view, "OPERATING_PROFIT") + " 应为 " + expectedOperating);
        assertEquals(0, expectedTotal.compareTo(cur(view, "TOTAL_PROFIT")));
        assertEquals(0, expectedNet.compareTo(cur(view, "NET_PROFIT")));
        // 指标卡与行值同源
        assertEquals(0, expectedNet.compareTo(view.getMetrics().getNetProfit()));
    }

    // ------------------------------------------------------------ 11 净利润 = 4103 本年净变动

    @Test
    @DisplayName("结转后净利润（累计）等于 4103 本年贷方净额")
    void netProfitMatchesYearProfitAccount() {
        post(LocalDate.of(2026, 11, 10), "1122", "6001", "800");
        post(LocalDate.of(2026, 11, 10), "6401", "1405", "500");
        post(LocalDate.of(2026, 12, 10), "1122", "6001", "1000");
        post(LocalDate.of(2026, 12, 10), "6401", "1405", "600");
        post(LocalDate.of(2026, 12, 11), "6602", "1002", "100");

        // 结转两个月：收入 1800 / 成本 1100 / 费用 100 → 净利 600
        postClosing(LocalDate.of(2026, 11, 30), "6001", "4103", "800");
        postClosing(LocalDate.of(2026, 11, 30), "4103", "6401", "500");
        postClosing(LocalDate.of(2026, 12, 20), "6001", "4103", "1000");
        postClosing(LocalDate.of(2026, 12, 20), "4103", "6401", "600");
        postClosing(LocalDate.of(2026, 12, 20), "4103", "6602", "100");

        ProfitStatementView view = profitStatementService.build(FROM, TO);
        BigDecimal netYtd = view.getRows().stream()
                .filter(r -> "NET_PROFIT".equals(r.getKey())).findFirst().orElseThrow().getYtd();

        assertEquals(0, new BigDecimal("600").compareTo(netYtd));
        assertEquals(0, netCredit("4103", TO).compareTo(netYtd), "净利润累计应等于 4103 本年贷方净额");
    }

    // ------------------------------------------------------------ 12 参数校验

    @Test
    @DisplayName("参数校验：from > to 与 to 晚于今天都报 10001")
    void paramValidation() {
        BusinessException e1 = assertThrows(BusinessException.class,
                () -> profitStatementService.build(LocalDate.of(2026, 12, 20), LocalDate.of(2026, 12, 1)));
        assertEquals(10001, e1.getCode());

        // 报表接口口径：截止日晚于今天要拦（用户误选未来期间）
        BusinessException e2 = assertThrows(BusinessException.class,
                () -> profitStatementService.build(null, LocalDate.now().plusDays(1)));
        assertEquals(10001, e2.getCode());

        // M52：报表之间组合取数（现金流量表间接法）不被这条规则挡，checkFuture=false 照常计算
        assertNotNull(profitStatementService.build(null, LocalDate.now().plusDays(1), false));
    }

    // ------------------------------------------------------------ 13 生产成本不是损益（M51-B）

    @Test
    @DisplayName("在制品不进利润表：5001 余额 300 时净利润 0，且资负表存货含 300、报表平")
    void productionCostIsNotProfitAndLoss() {
        post(LocalDate.of(2026, 12, 1), "1405", "2202", "1000");   // 采购入库 1000
        post(LocalDate.of(2026, 12, 5), "5001", "1405", "800");    // 领料 800（在制品增加）
        post(LocalDate.of(2026, 12, 8), "1405", "5001", "500");    // 完工入库 500（在制品减少）

        ProfitStatementView profit = profitStatementService.build(FROM, TO);
        assertEquals(0, BigDecimal.ZERO.compareTo(cur(profit, "NET_PROFIT")), "在制品变动不是损益，净利润必须为 0");
        assertEquals(0, BigDecimal.ZERO.compareTo(cur(profit, "UNMAPPED")), "5001 是成本类，不能落进未映射");
        assertTrue(profit.getUnmapped().isEmpty(), "5001 不应出现在未映射清单里");

        BalanceSheetView balance = balanceSheetService.build(TO);
        assertTrue(balance.getBalanced(), "diff=" + balance.getDiff());
        // 存货 = 1405（1000 − 800 + 500 = 700）+ 5001（800 − 500 = 300）= 1000
        assertEquals(0, new BigDecimal("1000").compareTo(amount(balance, "存货")));
        assertEquals(0, new BigDecimal("1000").compareTo(balance.getTotalAssets()));
        assertEquals(0, BigDecimal.ZERO.compareTo(amount(balance, "本年利润")), "在制品不能并进本年利润");
    }

    // ------------------------------------------------------------ helpers

    private ProfitStatementRow row(ProfitStatementView view, String key) {
        return view.getRows().stream().filter(r -> key.equals(r.getKey())).findFirst()
                .orElseThrow(() -> new AssertionError("利润表缺少行 " + key));
    }

    private BigDecimal cur(ProfitStatementView view, String key) {
        return row(view, key).getCurrent();
    }

    private BigDecimal amount(BalanceSheetView view, String name) {
        return view.getRows().stream().filter(r -> name.equals(r.getName())).findFirst()
                .orElseThrow(() -> new AssertionError("资产负债表缺少行 " + name)).getEndAmount();
    }

    /** 指定科目截至 to 的贷方净额（Σ贷 − Σ借），不排除结转凭证 */
    private BigDecimal netCredit(String subjectCode, LocalDate to) {
        List<Long> ids = voucherMapper.selectList(new LambdaQueryWrapper<FinVoucher>()
                        .eq(FinVoucher::getStatus, "POSTED")
                        .le(FinVoucher::getVoucherDate, to)).stream()
                .map(FinVoucher::getId).toList();
        BigDecimal net = BigDecimal.ZERO;
        for (Long id : ids) {
            for (FinVoucherLine line : voucherLineMapper.selectList(new LambdaQueryWrapper<FinVoucherLine>()
                    .eq(FinVoucherLine::getVoucherId, id)
                    .eq(FinVoucherLine::getSubjectCode, subjectCode))) {
                net = net.add(line.getCreditAmount() == null ? BigDecimal.ZERO : line.getCreditAmount())
                        .subtract(line.getDebitAmount() == null ? BigDecimal.ZERO : line.getDebitAmount());
            }
        }
        return net;
    }

    /** fin_account 是 KEEP 表，跨用例不清，插入必须幂等 */
    private void ensureUnmappedAccount() {
        boolean exists = accountMapper.selectList(null).stream()
                .anyMatch(a -> UNMAPPED_CODE.equals(a.getCode()));
        if (exists) {
            return;
        }
        FinAccount account = new FinAccount();
        account.setTenantId(1L);
        account.setCode(UNMAPPED_CODE);
        account.setName("测试未映射费用");
        account.setCategory("EXPENSE");
        account.setIsCash(false);
        account.setStatus("ENABLED");
        accountMapper.insert(account);
    }

    private void post(LocalDate date, String debitCode, String creditCode, String amount) {
        doPost(date, "PROFIT_STMT_TEST", debitCode, creditCode, amount);
    }

    private void postClosing(LocalDate date, String debitCode, String creditCode, String amount) {
        doPost(date, FinanceService.BIZ_TYPE_PERIOD_CLOSING, debitCode, creditCode, amount);
    }

    private void doPost(LocalDate date, String bizType, String debitCode, String creditCode, String amount) {
        BigDecimal amt = new BigDecimal(amount);
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(bizType);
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
