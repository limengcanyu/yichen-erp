package com.yichen;

import com.yichen.finance.dto.BalanceSheetRow;
import com.yichen.finance.dto.BalanceSheetView;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinAccount;
import com.yichen.finance.mapper.FinAccountMapper;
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
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M53 会计科目体系（设计见 docs/chart-of-accounts-design.md）。
 *
 * <p>三组守卫：
 * <ol>
 *   <li><b>种子科目全覆盖</b>——V60 加了科目却没改 {@code BalanceSheetService.ROWS}，
 *       明细行之和就会和分类合计差出一块，而 {@code diff} 仍是 0（它用两个全量值相减），用户看不出问题在哪；</li>
 *   <li><b>明细之和 == 分类合计</b>——把「漏配」从靠人看报表变成测试红灯；</li>
 *   <li><b>现金流归类配置</b>——双向科目不得配单一 item（坑 71 的延续）。</li>
 * </ol>
 */
class ChartOfAccountsTest extends PostgresIntegrationTest {

    private static final LocalDate AS_OF = LocalDate.of(2026, 12, 31);
    private static final AtomicLong BIZ_ID = new AtomicLong(770000L);

    /**
     * 测试专用科目的编码前缀，种子几何断言要把它排除掉。
     *
     * <p>{@code fin_account} 在 {@code PostgresIntegrationTest.KEEP_TABLES} 里（容器只建一次、
     * 种子由 Flyway 灌），所以跨测试类不清表。{@code ProfitStatementTest} 为了验证「未映射损益科目」
     * 会造一个 {@code 6999 测试未映射费用} 并留在库里——不排除的话本类的几何断言一跑批量就多 1
     * （坑 28 同源：KEEP 表上的固定数量断言必须能认出测试造的行）。{@code LedgerTest} 造的
     * {@code 100201} 子科目在自己 {@code @AfterEach} 里物理删除，不进这里。
     * M77 的 {@code ExpenseClaimTest} 造的 {@code 6699 测试停用费用} 虽在 {@code @AfterEach} 删掉，
     * 但用例中途失败会残留，同样进清单兜住。
     */
    private static final Set<String> TEST_ONLY_CODES = Set.of("6999", "6699");

    @Autowired private BalanceSheetService balanceSheetService;
    @Autowired private FinanceService financeService;
    @Autowired private FinAccountMapper accountMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
    }

    // ------------------------------------------------------------ 1 种子完整性

    @Test
    @DisplayName("V113 后科目表 60 个：资产 21 / 负债 16 / 权益 5 / 收入 5 / 支出 13")
    void seedAccountsComplete() {
        List<FinAccount> all = accountMapper.selectList(null).stream()
                .filter(a -> !TEST_ONLY_CODES.contains(a.getCode()))
                .toList();

        Map<String, Long> byCategory = all.stream()
                .collect(Collectors.groupingBy(FinAccount::getCategory, Collectors.counting()));

        assertEquals(60, all.size(), "总数变了要同步设计文档 §4 与 AGENTS.md 的科目清单；实际科目="
                + all.stream().map(FinAccount::getCode).sorted().collect(Collectors.joining(",")));
        assertEquals(21L, byCategory.getOrDefault("ASSET", 0L),
                "V65 委外多了 1408；V72 存货跌价多了 1471（备抵）；V91 采购发票价差多了 1404（材料成本差异）；"
                        + "V106 坏账准备多了 1231（备抵）");
        assertEquals(16L, byCategory.getOrDefault("LIABILITY", 0L),
                "V108 增值税多了 2221-01 进项税额 / 2221-02 销项税额；V111 附加税费多了 "
                        + "2221-03 城建税 / 2221-04 教育费附加 / 2221-05 地方教育附加；V112 税款缴纳多了 "
                        + "2221-06 未交增值税（2221 保留为父级不记账）；V113 企业所得税多了 2221-07 应交企业所得税");
        assertEquals(5L, byCategory.getOrDefault("EQUITY", 0L));
        assertEquals(5L, byCategory.getOrDefault("INCOME", 0L));

        // EXPENSE 同时承载成本类（5 开头，在制品）与损益类（6 开头），两者混在一列是既有设计（坑 66）
        long costSubjects = all.stream()
                .filter(a -> "EXPENSE".equals(a.getCategory()))
                .filter(a -> a.getCode() != null && a.getCode().startsWith("5"))
                .count();
        assertEquals(3L, costSubjects, "成本类：5001 生产成本 / 5002 生产成本差异 / 5101 制造费用");
        assertEquals(13L, byCategory.getOrDefault("EXPENSE", 0L), "EXPENSE = 3 成本类 + 10 损益类（V72 多了 6702 资产减值损失）");
    }

    // ------------------------------------------------------------ 2 全覆盖（核心守卫）

    @Test
    @DisplayName("种子科目全部被报表行覆盖：unmapped 为空")
    void allSeedAccountsCoveredByRows() {
        // 造一笔有余额的业务，确保科目真的进入余额集（余额集来自 subjectBalance，不是全表扫描）
        post(LocalDate.of(2026, 12, 10), "1002", "6001", "1000");

        BalanceSheetView view = balanceSheetService.build(AS_OF);

        assertTrue(view.getUnmapped().isEmpty(),
                "有科目没进 BalanceSheetService.ROWS：" + view.getUnmapped().stream()
                        .map(u -> u.getCode() + u.getName()).collect(Collectors.toList()));
    }

    // ------------------------------------------------------------ 3 明细之和 == 分类合计

    @Test
    @DisplayName("每个 section 的明细行之和 == 该 section 总计，且报表平衡")
    void detailRowsSumEqualsSectionTotal() {
        post(LocalDate.of(2026, 11, 30), "1002", "4001", "50000");
        post(LocalDate.of(2026, 12, 10), "1122", "6001", "3000");
        post(LocalDate.of(2026, 12, 12), "1403", "2202", "8000");
        post(LocalDate.of(2026, 12, 15), "1601", "2202", "20000");
        post(LocalDate.of(2026, 12, 18), "6602", "1002", "500");

        BalanceSheetView view = balanceSheetService.build(AS_OF);

        for (String section : List.of("ASSET", "LIABILITY", "EQUITY")) {
            BigDecimal detail = view.getRows().stream()
                    .filter(r -> section.equals(r.getSection()))
                    .filter(r -> !Boolean.TRUE.equals(r.getTotal()) && !Boolean.TRUE.equals(r.getSummary()))
                    .map(BalanceSheetRow::getEndAmount)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal total = view.getRows().stream()
                    .filter(r -> section.equals(r.getSection()))
                    .filter(r -> Boolean.TRUE.equals(r.getTotal()))
                    .map(BalanceSheetRow::getEndAmount)
                    .findFirst()
                    .orElseThrow();
            assertEquals(0, total.compareTo(detail),
                    section + " 明细之和 " + detail + " ≠ 合计 " + total + "（有科目没配报表行）");
        }
        assertTrue(view.getBalanced(), "diff=" + view.getDiff());
    }

    @Test
    @DisplayName("小计行 = 本组明细之和（流动资产/非流动资产/流动负债/非流动负债）")
    void subtotalEqualsGroupDetailSum() {
        post(LocalDate.of(2026, 12, 12), "1403", "2202", "8000");     // 流动资产 / 流动负债
        post(LocalDate.of(2026, 12, 15), "1601", "2501", "20000");     // 非流动资产 / 非流动负债
        post(LocalDate.of(2026, 12, 16), "1101", "1002", "3000");      // 流动资产（交易性金融资产）

        BalanceSheetView view = balanceSheetService.build(AS_OF);

        assertSubtotal(view, "ASSET", "CURRENT", "流动资产合计");
        assertSubtotal(view, "ASSET", "NON_CURRENT", "非流动资产合计");
        assertSubtotal(view, "LIABILITY", "CURRENT", "流动负债合计");
        assertSubtotal(view, "LIABILITY", "NON_CURRENT", "非流动负债合计");

        // 流动资产 = 1002 贷 3000（−3000）+ 1101 借 3000 + 1403 借 8000 = 8000
        assertEquals(0, new BigDecimal("8000").compareTo(amount(view, "流动资产合计")));
        assertEquals(0, new BigDecimal("20000").compareTo(amount(view, "非流动资产合计")));
        assertEquals(0, new BigDecimal("8000").compareTo(amount(view, "流动负债合计")));
        assertEquals(0, new BigDecimal("20000").compareTo(amount(view, "非流动负债合计")));
    }

    // ------------------------------------------------------------ 4 新科目进对的行

    @Test
    @DisplayName("原材料 1403 与库存商品 1405 同列「存货」，制造费用 5101 也在存货")
    void rawMaterialAndOverheadLandInInventory() {
        post(LocalDate.of(2026, 12, 12), "1403", "2202", "6000");
        post(LocalDate.of(2026, 12, 13), "1405", "2202", "2000");
        post(LocalDate.of(2026, 12, 14), "5101", "2202", "1500");

        BalanceSheetView view = balanceSheetService.build(AS_OF);

        assertEquals(0, new BigDecimal("9500").compareTo(amount(view, "存货")),
                "存货 = 1403 + 1405 + 5101");
        assertTrue(row(view, "存货").getCodes().contains("1403"));
        assertTrue(row(view, "存货").getCodes().contains("5101"));
    }

    @Test
    @DisplayName("应付职工薪酬 2211 / 应交税费 2221 各有独立行且在流动负债组")
    void newLiabilityAccountsHaveOwnRows() {
        post(LocalDate.of(2026, 12, 12), "6602", "2211", "7000");
        post(LocalDate.of(2026, 12, 13), "6602", "2221", "1300");

        BalanceSheetView view = balanceSheetService.build(AS_OF);

        assertEquals(0, new BigDecimal("7000").compareTo(amount(view, "应付职工薪酬")));
        assertEquals(0, new BigDecimal("1300").compareTo(amount(view, "应交税费")));
        assertEquals("CURRENT", row(view, "应付职工薪酬").getSubSection());
        assertEquals("CURRENT", row(view, "应交税费").getSubSection());
    }

    @Test
    @DisplayName("无形资产按净值列示：1701 借 10000 − 1702 贷 2500 = 7500")
    void intangibleNetOfAmortization() {
        post(LocalDate.of(2026, 12, 12), "1701", "2202", "10000");
        // 摊销：借 6602 / 贷 1702（1702 是备抵科目，贷方余额在 subjectBalance 里是负数）
        post(LocalDate.of(2026, 12, 31), "6602", "1702", "2500");

        BalanceSheetView view = balanceSheetService.build(AS_OF);

        assertEquals(0, new BigDecimal("7500").compareTo(amount(view, "无形资产")));
        assertEquals("NON_CURRENT", row(view, "无形资产").getSubSection());
        assertTrue(view.getBalanced(), "diff=" + view.getDiff());
    }

    @Test
    @DisplayName("预付账款 1123 / 其他应收款 1221 进流动资产，不并进「应收账款」")
    void prepaidAndOtherReceivableAreSeparateRows() {
        post(LocalDate.of(2026, 12, 12), "1123", "1002", "4000");
        post(LocalDate.of(2026, 12, 13), "1221", "1002", "1500");
        post(LocalDate.of(2026, 12, 14), "1122", "6001", "900");

        BalanceSheetView view = balanceSheetService.build(AS_OF);

        assertEquals(0, new BigDecimal("4000").compareTo(amount(view, "预付账款")));
        assertEquals(0, new BigDecimal("1500").compareTo(amount(view, "其他应收款")));
        assertEquals(0, new BigDecimal("900").compareTo(amount(view, "应收账款")), "应收账款只算 1122");
    }

    // ------------------------------------------------------------ 5 现金流配置

    @Test
    @DisplayName("新增科目现金流归类：方向单一的配 item，双向的只配 category")
    void cashFlowConfigForNewAccounts() {
        FinAccount prepaid = account("1123");
        assertEquals("OPERATING", prepaid.getCashFlowCategory());
        assertEquals("购买商品、接受劳务支付的现金", prepaid.getCashFlowItem());

        FinAccount payroll = account("2211");
        assertEquals("支付给职工以及为职工支付的现金", payroll.getCashFlowItem());

        FinAccount tax = account("2221");
        assertEquals("支付的各项税费", tax.getCashFlowItem());

        // 双向科目：类别要有，item 必须为空（配单项会把「借入」与「偿还」显成一行净额）
        FinAccount shortLoan = account("2001");
        assertEquals("FINANCING", shortLoan.getCashFlowCategory());
        assertNull(shortLoan.getCashFlowItem(), "短期借款借入/偿还双向，不能配单一 item");

        FinAccount longLoan = account("2501");
        assertEquals("FINANCING", longLoan.getCashFlowCategory());
        assertNull(longLoan.getCashFlowItem());

        // 现金等价物
        assertTrue(account("1012").getIsCash(), "其他货币资金是现金等价物");
        assertFalse(account("1123").getIsCash());
    }

    @Test
    @DisplayName("既有损益类科目已补 item：6601/6602/6603 → 支付其他与经营活动有关的现金")
    void legacyExpenseAccountsItemBackfilled() {
        for (String code : List.of("6601", "6602", "6603")) {
            assertEquals("支付其他与经营活动有关的现金", account(code).getCashFlowItem(), code);
        }
        assertEquals("销售商品、提供劳务收到的现金", account("6051").getCashFlowItem());
        assertEquals("购买商品、接受劳务支付的现金", account("6402").getCashFlowItem());
        // 财务费用（手续费 vs 利息双向）刻意留空
        assertNull(account("6604").getCashFlowItem(), "财务费用方向不唯一，不配 item");
    }

    // ------------------------------------------------------------ helpers

    private void assertSubtotal(BalanceSheetView view, String section, String subSection, String rowName) {
        BigDecimal detail = view.getRows().stream()
                .filter(r -> section.equals(r.getSection()) && subSection.equals(r.getSubSection()))
                .filter(r -> !Boolean.TRUE.equals(r.getSummary()) && !Boolean.TRUE.equals(r.getTotal()))
                .map(BalanceSheetRow::getEndAmount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        assertEquals(0, amount(view, rowName).compareTo(detail),
                rowName + " 与同组明细之和不一致");
    }

    private FinAccount account(String code) {
        return accountMapper.selectList(null).stream()
                .filter(a -> code.equals(a.getCode()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("缺少科目 " + code + "（V60 没执行？）"));
    }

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
        req.setBizType("CHART_OF_ACCOUNTS_TEST");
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
