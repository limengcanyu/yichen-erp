package com.yichen;

import com.yichen.common.BusinessException;
import com.yichen.finance.dto.CashFlowRow;
import com.yichen.finance.dto.CashFlowSection;
import com.yichen.finance.dto.CashFlowView;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinAccount;
import com.yichen.finance.mapper.FinAccountMapper;
import com.yichen.finance.service.CashFlowService;
import com.yichen.finance.service.FinanceService;
import com.yichen.framework.config.TenantContext;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M36 现金流量表（直接法，设计见 docs/cash-flow-design.md）。
 *
 * <p>五条口径：① 现金流 = 含现金科目的凭证按对方科目归类，cashNet=0 跳过；
 * ② 一笔现金流按对方科目金额占比拆项目、最后一行补差；③ 未配归类进 unmapped 但金额仍计入净增加额；
 * ④ OPENING 凭证不是现金流但它的现金算进期初；⑤ 恒等式 三节净额 + unmapped == 期末 − 期初。
 */
class CashFlowTest extends PostgresIntegrationTest {

    private static final LocalDate FROM = LocalDate.of(2026, 12, 1);
    private static final LocalDate TO = LocalDate.of(2026, 12, 31);
    private static final AtomicLong BIZ_ID = new AtomicLong(880000L);
    /** 测试专用投资活动科目（fin_account 是 KEEP 表，插一次就一直在） */
    private static final long INVEST_ACCOUNT_ID = 901L;

    @Autowired private CashFlowService cashFlowService;
    @Autowired private FinanceService financeService;
    @Autowired private FinAccountMapper accountMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        ensureInvestingAccount();
    }

    // ------------------------------------------------------------ 1 空账套

    @Test
    @DisplayName("空账套：三节都在、金额全 0、现金 0、平衡")
    void emptyLedger() {
        CashFlowView view = cashFlowService.report(FROM, TO);

        assertEquals(FROM, view.getFrom());
        assertEquals(TO, view.getTo());
        assertEquals(3, view.getSections().size());
        assertEquals("OPERATING", view.getSections().get(0).getCategory());
        assertEquals("INVESTING", view.getSections().get(1).getCategory());
        assertEquals("FINANCING", view.getSections().get(2).getCategory());
        for (CashFlowSection s : view.getSections()) {
            assertTrue(s.getRows().isEmpty(), s.getCategory());
            assertEquals(0, BigDecimal.ZERO.compareTo(s.getNet()), s.getCategory());
        }
        assertEquals(0, BigDecimal.ZERO.compareTo(view.getNetIncrease()));
        assertEquals(0, BigDecimal.ZERO.compareTo(view.getOpeningCash()));
        assertEquals(0, BigDecimal.ZERO.compareTo(view.getClosingCash()));
        assertEquals(0, BigDecimal.ZERO.compareTo(view.getDiff()));
        assertTrue(view.getBalanced());
        assertTrue(view.getUnmapped().isEmpty());
    }

    // ------------------------------------------------------------ 2 经营流入

    @Test
    @DisplayName("经营流入：借 1002 / 贷 1122 1560 → 销售商品收到的现金 1560")
    void operatingInflow() {
        post(TO, "CASH_FLOW_TEST", dr("1002", "1560"), cr("1122", "1560"));

        CashFlowView view = cashFlowService.report(FROM, TO);

        assertEquals(0, new BigDecimal("1560").compareTo(amount(view, "销售商品、提供劳务收到的现金")));
        assertEquals(0, new BigDecimal("1560").compareTo(section(view, "OPERATING").getNet()));
        assertEquals(0, new BigDecimal("1560").compareTo(view.getNetIncrease()));
        assertEquals(0, BigDecimal.ZERO.compareTo(view.getOpeningCash()));
        assertEquals(0, new BigDecimal("1560").compareTo(view.getClosingCash()));
        assertTrue(view.getBalanced(), "diff=" + view.getDiff());
    }

    // ------------------------------------------------------------ 3 经营流出

    @Test
    @DisplayName("经营流出：借 2202 / 贷 1002 500 → 购买商品支付的现金 -500")
    void operatingOutflow() {
        post(TO, "CASH_FLOW_TEST", dr("2202", "500"), cr("1002", "500"));

        CashFlowView view = cashFlowService.report(FROM, TO);

        assertEquals(0, new BigDecimal("-500").compareTo(amount(view, "购买商品、接受劳务支付的现金")));
        assertEquals(0, new BigDecimal("-500").compareTo(view.getNetIncrease()));
        assertEquals(0, new BigDecimal("-500").compareTo(view.getClosingCash()));
        assertTrue(view.getBalanced(), "diff=" + view.getDiff());
    }

    // ------------------------------------------------------------ 4 无现金凭证忽略

    @Test
    @DisplayName("无现金凭证忽略：借 1405 / 贷 2202 1000 → 三节全 0")
    void nonCashVoucherIgnored() {
        post(TO, "CASH_FLOW_TEST", dr("1405", "1000"), cr("2202", "1000"));

        CashFlowView view = cashFlowService.report(FROM, TO);

        for (CashFlowSection s : view.getSections()) {
            assertTrue(s.getRows().isEmpty(), s.getCategory());
        }
        assertEquals(0, BigDecimal.ZERO.compareTo(view.getNetIncrease()));
        assertEquals(0, BigDecimal.ZERO.compareTo(view.getClosingCash()));
        assertTrue(view.getBalanced());
    }

    // ------------------------------------------------------------ 5 账户内部划转

    @Test
    @DisplayName("账户内部划转不是现金流：借 1002 / 贷 1001 300 → 三节全 0，现金合计仍 0")
    void internalTransferIgnored() {
        post(TO, "CASH_FLOW_TEST", dr("1002", "300"), cr("1001", "300"));

        CashFlowView view = cashFlowService.report(FROM, TO);

        for (CashFlowSection s : view.getSections()) {
            assertTrue(s.getRows().isEmpty(), s.getCategory());
        }
        assertEquals(0, BigDecimal.ZERO.compareTo(view.getNetIncrease()));
        // 1002 +300 / 1001 -300 → 合计仍 0
        assertEquals(0, BigDecimal.ZERO.compareTo(view.getClosingCash()));
        assertTrue(view.getBalanced());
        assertTrue(view.getUnmapped().isEmpty(), "划转不该产生未归类科目");
    }

    // ------------------------------------------------------------ 6 OPENING 排除但进期初

    @Test
    @DisplayName("期初凭证不是现金流，但它的现金进期初余额（区间覆盖期初日也一样）")
    void openingExcludedButInBalance() {
        // 期初：借 1002 20000 / 贷 4001 20000，日期 2026-11-30（启用期间首日 − 1 天）
        post(LocalDate.of(2026, 11, 30), FinanceService.BIZ_TYPE_OPENING,
                dr("1002", "20000"), cr("4001", "20000"));

        // a) 12 月报表：期初凭证在区间外，期初余额要含它
        CashFlowView dec = cashFlowService.report(FROM, TO);
        assertEquals(0, new BigDecimal("20000").compareTo(dec.getOpeningCash()), "期初现金要含 OPENING");
        assertEquals(0, new BigDecimal("20000").compareTo(dec.getClosingCash()));
        assertEquals(0, BigDecimal.ZERO.compareTo(dec.getNetIncrease()), "期初不能算成流入");
        assertTrue(dec.getBalanced(), "diff=" + dec.getDiff());

        // b) 11 月报表：区间恰好覆盖期初日，仍不能算流入，期初也要是 20000
        CashFlowView nov = cashFlowService.report(LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30));
        assertEquals(0, new BigDecimal("20000").compareTo(nov.getOpeningCash()), "覆盖期初日时期初仍是 20000");
        assertEquals(0, new BigDecimal("20000").compareTo(nov.getClosingCash()));
        assertEquals(0, BigDecimal.ZERO.compareTo(nov.getNetIncrease()), "覆盖期初日时也不能算流入");
        assertTrue(nov.getBalanced(), "diff=" + nov.getDiff());
    }

    // ------------------------------------------------------------ 7 多行分摊

    @Test
    @DisplayName("多行按占比分摊：借 1002 1000 / 贷 1122 600 / 贷 6001 400 → 同一项目合并 1000")
    void multiLineAllocation() {
        post(TO, "CASH_FLOW_TEST", dr("1002", "1000"), cr("1122", "600"), cr("6001", "400"));

        CashFlowView view = cashFlowService.report(FROM, TO);

        // 1122 与 6001 同归「销售商品、提供劳务收到的现金」
        assertEquals(1, section(view, "OPERATING").getRows().size());
        assertEquals(0, new BigDecimal("1000").compareTo(amount(view, "销售商品、提供劳务收到的现金")));
        assertEquals(0, new BigDecimal("1000").compareTo(view.getNetIncrease()));
        assertTrue(view.getBalanced(), "diff=" + view.getDiff());
    }

    // ------------------------------------------------------------ 8 未归类

    @Test
    @DisplayName("未配归类的科目进 unmapped，金额仍计入净增加额，报表仍然平")
    void unmappedReported() {
        // 4103 本年利润 没配 cash_flow_category
        post(TO, "CASH_FLOW_TEST", dr("1002", "800"), cr("4103", "800"));

        CashFlowView view = cashFlowService.report(FROM, TO);

        for (CashFlowSection s : view.getSections()) {
            assertTrue(s.getRows().isEmpty(), s.getCategory());
        }
        assertEquals(1, view.getUnmapped().size());
        assertEquals("4103", view.getUnmapped().get(0).getSubjectCode());
        assertEquals("本年利润", view.getUnmapped().get(0).getSubjectName());
        assertEquals(0, new BigDecimal("800").compareTo(view.getUnmapped().get(0).getAmount()));
        assertEquals(0, new BigDecimal("800").compareTo(view.getNetIncrease()), "未归类不能从净增加额里消失");
        assertEquals(0, new BigDecimal("800").compareTo(view.getClosingCash()));
        assertTrue(view.getBalanced(), "diff=" + view.getDiff());
    }

    // ------------------------------------------------------------ 9 投资 + 筹资分节

    @Test
    @DisplayName("投资与筹资分节：购建固定资产 -3000 + 吸收投资 10000 → 净增加 7000")
    void investmentAndFinancing() {
        // 投资：借 1601 / 贷 1002 3000
        post(TO, "CASH_FLOW_TEST", dr("1601", "3000"), cr("1002", "3000"));
        // 筹资：借 1002 / 贷 4001 10000
        post(TO, "CASH_FLOW_TEST", dr("1002", "10000"), cr("4001", "10000"));

        CashFlowView view = cashFlowService.report(FROM, TO);

        assertEquals(0, new BigDecimal("-3000")
                .compareTo(amount(view, "购建固定资产、无形资产和其他长期资产支付的现金")));
        assertEquals(0, new BigDecimal("-3000").compareTo(section(view, "INVESTING").getNet()));
        assertEquals(0, new BigDecimal("10000").compareTo(section(view, "FINANCING").getNet()));
        assertEquals(0, BigDecimal.ZERO.compareTo(section(view, "OPERATING").getNet()));
        assertEquals(0, new BigDecimal("7000").compareTo(view.getNetIncrease()));
        assertEquals(0, new BigDecimal("7000").compareTo(view.getClosingCash()));
        assertTrue(view.getBalanced(), "diff=" + view.getDiff());
    }

    // ------------------------------------------------------------ 10 参数校验

    @Test
    @DisplayName("参数校验：from 为空 / from 晚于 to 都报 10001")
    void requiresValidRange() {
        BusinessException noFrom = assertThrows(BusinessException.class,
                () -> cashFlowService.report(null, TO));
        assertEquals(10001, noFrom.getCode());

        BusinessException reversed = assertThrows(BusinessException.class,
                () -> cashFlowService.report(TO, FROM));
        assertEquals(10001, reversed.getCode());
    }

    // ------------------------------------------------------------ helpers

    private CashFlowSection section(CashFlowView view, String category) {
        return view.getSections().stream()
                .filter(s -> category.equals(s.getCategory())).findFirst()
                .orElseThrow(() -> new AssertionError("缺少节 " + category));
    }

    private BigDecimal amount(CashFlowView view, String item) {
        return view.getSections().stream()
                .flatMap(s -> s.getRows().stream())
                .filter(r -> item.equals(r.getItem()))
                .map(CashFlowRow::getAmount)
                .findFirst()
                .orElseThrow(() -> new AssertionError("报表缺少项目 " + item));
    }

    /** 投资活动科目只造一次（fin_account 是 KEEP 表，跨用例不清） */
    private void ensureInvestingAccount() {
        boolean exists = accountMapper.selectList(null).stream()
                .anyMatch(a -> "1601".equals(a.getCode()));
        if (exists) return;
        FinAccount acc = new FinAccount();
        acc.setId(INVEST_ACCOUNT_ID);
        acc.setTenantId(1L);
        acc.setCode("1601");
        acc.setName("固定资产");
        acc.setCategory("ASSET");
        acc.setIsCash(false);
        acc.setCashFlowCategory("INVESTING");
        acc.setCashFlowItem("购建固定资产、无形资产和其他长期资产支付的现金");
        accountMapper.insert(acc);
    }

    private record Line(String code, BigDecimal debit, BigDecimal credit) {}

    private static Line dr(String code, String amount) {
        return new Line(code, new BigDecimal(amount), null);
    }

    private static Line cr(String code, String amount) {
        return new Line(code, null, new BigDecimal(amount));
    }

    private void post(LocalDate date, String bizType, Line... lines) {
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(bizType);
        req.setBizId(BIZ_ID.incrementAndGet());
        req.setVoucherDate(date);
        List<VoucherPostRequest.Line> reqLines = new ArrayList<>();
        for (Line line : lines) {
            VoucherPostRequest.Line l = new VoucherPostRequest.Line();
            l.setSubjectCode(line.code());
            l.setDebitAmount(line.debit());
            l.setCreditAmount(line.credit());
            l.setSummary("现金流量测试");
            reqLines.add(l);
        }
        req.setLines(reqLines);
        financeService.post(req);
    }
}
