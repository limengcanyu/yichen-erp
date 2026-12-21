package com.yichen;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.finance.dto.BalanceSheetRow;
import com.yichen.finance.dto.BalanceSheetView;
import com.yichen.finance.dto.SubjectBalanceRow;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.dto.YearClosingView;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.entity.FinVoucherLine;
import com.yichen.finance.mapper.FinVoucherLineMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import com.yichen.finance.service.BalanceSheetService;
import com.yichen.finance.service.FinPeriodService;
import com.yichen.finance.service.FinanceService;
import com.yichen.finance.service.ProfitTransferService;
import com.yichen.finance.service.YearClosingService;
import com.yichen.framework.config.TenantContext;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M35-B 年度结转（设计见 docs/year-closing-design.md）。
 *
 * <p>用「去年 12 月」当被测年度（本年度 = {@code LocalDate.now().getYear() - 1}），避开「不能结转未来年度」。
 * <p>造数走 {@link FinanceService#post}：收入 = 借 1122 / 贷 6001，成本 = 借 6401 / 贷 1405，
 * 关账后结转损益把损益归到 4103，再年结把 4103 归到 4104。
 */
class YearClosingTest extends PostgresIntegrationTest {

    /** 被测年度：去年（跑在任何一个自然年都合法） */
    private static final int YEAR = LocalDate.now().getYear() - 1;
    private static final String DEC = YEAR + "-12";
    private static final String DEC_EVE = (YEAR - 1) + "-12";

    private static final AtomicLong BIZ_ID = new AtomicLong(980000L);

    @Autowired private FinanceService financeService;
    @Autowired private FinPeriodService periodService;
    @Autowired private ProfitTransferService profitTransferService;
    @Autowired private YearClosingService yearClosingService;
    @Autowired private BalanceSheetService balanceSheetService;
    @Autowired private FinVoucherMapper voucherMapper;
    @Autowired private FinVoucherLineMapper lineMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
    }

    // ------------------------------------------------------------ 1 前置：12 月未关账

    @Test
    @DisplayName("12 月未关账时年结 30002，文案指向会计期间关账")
    void requiresDecemberClosed() {
        seedProfit(DEC, "1000", "600");
        BusinessException e = assertThrows(BusinessException.class, () -> yearClosingService.transfer(YEAR));
        assertEquals(30002, e.getCode());
        assertTrue(e.getMessage().contains("请先关闭 " + DEC), e.getMessage());
        assertEquals(0, countYearClosingVouchers());
    }

    // ------------------------------------------------------------ 2 前置：12 月未结转损益

    @Test
    @DisplayName("12 月已关账但未结转损益时年结 30002")
    void requiresDecemberProfitTransferred() {
        seedProfit(DEC, "1000", "600");
        periodService.close(DEC, "年结测试");
        BusinessException e = assertThrows(BusinessException.class, () -> yearClosingService.transfer(YEAR));
        assertEquals(30002, e.getCode());
        assertTrue(e.getMessage().contains("期末结转损益"), e.getMessage());
        assertEquals(0, countYearClosingVouchers());
    }

    // ------------------------------------------------------------ 3 正常年结

    @Test
    @DisplayName("年结把 4103 净利 400 转到 4104：借 4103 400 / 贷 4104 400")
    void movesYearProfitToRetained() {
        closeYearWithProfit(DEC, "1000", "600");

        YearClosingView view = yearClosingService.transfer(YEAR);
        assertEquals("POSTED", view.getStatus());
        assertNotNull(view.getVoucherNo());
        assertEquals(0, new BigDecimal("400").compareTo(view.getAmount()));
        assertEquals(2, view.getLineCount());
        assertEquals(yearEnd(YEAR), view.getVoucherDate());

        FinVoucher voucher = yearClosingVoucher(YEAR);
        assertEquals(FinanceService.BIZ_TYPE_YEAR_CLOSING, voucher.getBizType());
        assertEquals(YEAR, voucher.getBizId().intValue());
        assertEquals("年结-" + YEAR, voucher.getBizNo());
        assertTrue(voucher.getDocNo().matches("PZ\\d{8}-\\d{3,}"), voucher.getDocNo());
        assertEquals(0, voucher.getTotalDebit().compareTo(voucher.getTotalCredit()));

        List<FinVoucherLine> lines = lines(voucher.getId());
        assertAmount(lines, "4103", "400", "0");
        assertAmount(lines, "4104", "0", "400");

        assertEquals(0, balance("4103").compareTo(BigDecimal.ZERO));
        assertEquals(0, new BigDecimal("400").compareTo(balance("4104")));
    }

    // ------------------------------------------------------------ 4 亏损年度反向分录

    @Test
    @DisplayName("亏损年度反向：借 4104 / 贷 4103，4103 归零、4104 为负")
    void closesLossYearInReverseDirection() {
        // 只有成本 1000，无收入 → 结转后 4103 在借方 1000（累计亏损）
        closeYearWithProfit(DEC, "0", "1000");

        YearClosingView view = yearClosingService.transfer(YEAR);
        assertEquals("POSTED", view.getStatus());
        assertEquals(0, new BigDecimal("1000").compareTo(view.getAmount()));

        List<FinVoucherLine> lines = lines(yearClosingVoucher(YEAR).getId());
        assertAmount(lines, "4104", "1000", "0");
        assertAmount(lines, "4103", "0", "1000");

        assertEquals(0, balance("4103").compareTo(BigDecimal.ZERO));
        assertEquals(0, new BigDecimal("-1000").compareTo(balance("4104")));
    }

    // ------------------------------------------------------------ 5 重复年结

    @Test
    @DisplayName("同年重复年结 30002，文案带已有凭证号与「反年结」")
    void rejectsSecondClosingSameYear() {
        closeYearWithProfit(DEC, "1000", "600");
        String firstNo = yearClosingService.transfer(YEAR).getVoucherNo();

        BusinessException e = assertThrows(BusinessException.class, () -> yearClosingService.transfer(YEAR));
        assertEquals(30002, e.getCode());
        assertTrue(e.getMessage().contains(firstNo), e.getMessage());
        assertTrue(e.getMessage().contains("反年结"), e.getMessage());
        assertEquals(1, countYearClosingVouchers());
    }

    // ------------------------------------------------------------ 6 零利润

    @Test
    @DisplayName("4103 余额为 0 时 30002「无利润可结转」，不落空凭证")
    void rejectsZeroProfit() {
        // 收入 1000 = 成本 1000 → 结转后 4103 = 0，但结转凭证存在（前置 2 满足）
        closeYearWithProfit(DEC, "1000", "1000");
        assertEquals(0, balance("4103").compareTo(BigDecimal.ZERO));

        BusinessException e = assertThrows(BusinessException.class, () -> yearClosingService.transfer(YEAR));
        assertEquals(30002, e.getCode());
        assertTrue(e.getMessage().contains("无利润可结转"), e.getMessage());
        assertEquals(0, countYearClosingVouchers());
    }

    // ------------------------------------------------------------ 7 禁止逆序补做

    @Test
    @DisplayName("更晚年度已年结时，补做更早年度 30002")
    void rejectsBackwardYearClosing() {
        // 先备好两个年度都能年结
        closeYearWithProfit(DEC_EVE, "500", "0");
        closeYearWithProfit(DEC, "1000", "600");

        yearClosingService.transfer(YEAR);   // 年结去年（更晚的年度）成功

        BusinessException e = assertThrows(BusinessException.class,
                () -> yearClosingService.transfer(YEAR - 1));
        assertEquals(30002, e.getCode());
        assertTrue(e.getMessage().contains("请先反年结 " + YEAR), e.getMessage());
        assertEquals(1, countYearClosingVouchers());
    }

    // ------------------------------------------------------------ 8 与资产负债表联动

    @Test
    @DisplayName("年结后本年利润行归零、未分配利润行承接，权益合计不变；次年年初列同样正确")
    void balanceSheetReflectsRetainedEarnings() {
        closeYearWithProfit(DEC, "1000", "600");
        BigDecimal equityBefore = balanceSheetService.build(yearEnd(YEAR)).getTotalEquity();
        yearClosingService.transfer(YEAR);

        BalanceSheetView endOfYear = balanceSheetService.build(yearEnd(YEAR));
        assertEquals(0, endOfYear.getTotalEquity().compareTo(equityBefore), "年结是权益内部转移，合计不能变");
        assertEquals(0, line(endOfYear, "本年利润").getEndAmount().compareTo(BigDecimal.ZERO));
        assertEquals(0, new BigDecimal("400").compareTo(line(endOfYear, "未分配利润").getEndAmount()));
        assertTrue(endOfYear.getBalanced());

        // 次年年中：年初列 = 上年 12-31，未分配利润应有值、本年利润为 0
        BalanceSheetView nextYear = balanceSheetService.build(LocalDate.of(YEAR + 1, 6, 30));
        assertEquals(LocalDate.of(YEAR, 12, 31), nextYear.getBeginDate());
        assertEquals(0, new BigDecimal("400").compareTo(line(nextYear, "未分配利润").getBeginAmount()));
        assertEquals(0, line(nextYear, "本年利润").getBeginAmount().compareTo(BigDecimal.ZERO));
        assertTrue(nextYear.getBalanced());
    }

    // ------------------------------------------------------------ 9 反年结

    @Test
    @DisplayName("反年结后 4103 恢复 400、4104 归零、凭证逻辑删除，可重新年结")
    void rollbackRestoresYearProfit() {
        closeYearWithProfit(DEC, "1000", "600");
        String docNo = yearClosingService.transfer(YEAR).getVoucherNo();

        YearClosingView rolledBack = yearClosingService.rollback(YEAR);
        assertEquals("NONE", rolledBack.getStatus());
        assertEquals(0, countYearClosingVouchers());
        assertEquals(0, new BigDecimal("400").compareTo(balance("4103")));
        assertEquals(0, balance("4104").compareTo(BigDecimal.ZERO));

        // 逻辑删除：行还在库里（jdbc 直查，绕开 @TableLogic 与租户拦截器）
        Boolean deleted = jdbc.queryForObject(
                "SELECT deleted FROM fin_voucher WHERE doc_no = ?", Boolean.class, docNo);
        assertEquals(Boolean.TRUE, deleted);

        // 重新年结能成功，且单号不与已删凭证重号（取号含已删行）
        String secondNo = yearClosingService.transfer(YEAR).getVoucherNo();
        assertNotEquals(docNo, secondNo, "重新年结不能与已逻辑删除的凭证重号");
        assertEquals(1, countYearClosingVouchers());
    }

    // ------------------------------------------------------------ 10 逆向守卫

    @Test
    @DisplayName("年结后禁止反结转损益与反关账，反年结后才放行")
    void reverseGuards() {
        closeYearWithProfit(DEC, "1000", "600");
        yearClosingService.transfer(YEAR);

        BusinessException rollbackClosing = assertThrows(BusinessException.class,
                () -> profitTransferService.rollback(DEC));
        assertEquals(30002, rollbackClosing.getCode());
        assertTrue(rollbackClosing.getMessage().contains("请先反年结 " + YEAR), rollbackClosing.getMessage());

        BusinessException reopen = assertThrows(BusinessException.class,
                () -> periodService.reopen(DEC, "想改账"));
        assertEquals(30002, reopen.getCode());
        assertTrue(reopen.getMessage().contains("请先反年结 " + YEAR));

        // 反年结之后两道闸都放行
        yearClosingService.rollback(YEAR);
        assertEquals("NONE", profitTransferService.rollback(DEC).getClosingStatus());
        assertEquals("OPEN", periodService.reopen(DEC, "反年结后改账").getStatus());
    }

    // ------------------------------------------------------------ 造数

    /** 造「收入 / 成本 + 关 12 月 + 结转 12 月」，为年结准备前置条件 */
    private void closeYearWithProfit(String december, String revenue, String cost) {
        YearMonth ym = YearMonth.parse(december);
        if (new BigDecimal(revenue).signum() > 0) {
            post(ym.atDay(10), "1122", "6001", revenue);
        }
        if (new BigDecimal(cost).signum() > 0) {
            post(ym.atDay(11), "6401", "1405", cost);
        }
        periodService.close(december, "年结测试");
        profitTransferService.transfer(december);
    }

    private void seedProfit(String december, String revenue, String cost) {
        YearMonth ym = YearMonth.parse(december);
        post(ym.atDay(10), "1122", "6001", revenue);
        post(ym.atDay(11), "6401", "1405", cost);
    }

    private FinVoucher post(LocalDate date, String debitCode, String creditCode, String amount) {
        BigDecimal amt = new BigDecimal(amount);
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType("PERIOD_TEST3");
        req.setBizId(BIZ_ID.incrementAndGet());
        req.setVoucherDate(date);
        req.setRemark("M35-B 年度结转测试");
        VoucherPostRequest.Line debit = new VoucherPostRequest.Line();
        debit.setSubjectCode(debitCode);
        debit.setSummary("测试借方");
        debit.setDebitAmount(amt);
        VoucherPostRequest.Line credit = new VoucherPostRequest.Line();
        credit.setSubjectCode(creditCode);
        credit.setSummary("测试贷方");
        credit.setCreditAmount(amt);
        req.setLines(List.of(debit, credit));
        return financeService.post(req);
    }

    // ------------------------------------------------------------ 断言辅助

    private FinVoucher yearClosingVoucher(int year) {
        FinVoucher v = voucherMapper.selectOne(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, FinanceService.BIZ_TYPE_YEAR_CLOSING)
                .eq(FinVoucher::getBizId, (long) year));
        assertNotNull(v, "应存在 " + year + " 的年结凭证");
        return v;
    }

    private long countYearClosingVouchers() {
        return voucherMapper.selectCount(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, FinanceService.BIZ_TYPE_YEAR_CLOSING));
    }

    private List<FinVoucherLine> lines(Long voucherId) {
        return lineMapper.selectList(new LambdaQueryWrapper<FinVoucherLine>()
                .eq(FinVoucherLine::getVoucherId, voucherId)
                .orderByAsc(FinVoucherLine::getLineNo));
    }

    private void assertAmount(List<FinVoucherLine> lines, String code, String debit, String credit) {
        FinVoucherLine line = lines.stream().filter(l -> code.equals(l.getSubjectCode())).findFirst()
                .orElseThrow(() -> new AssertionError("缺少科目分录：" + code));
        assertEquals(0, new BigDecimal(debit).compareTo(line.getDebitAmount()),
                code + " 借方应为 " + debit + "，实际 " + line.getDebitAmount());
        assertEquals(0, new BigDecimal(credit).compareTo(line.getCreditAmount()),
                code + " 贷方应为 " + credit + "，实际 " + line.getCreditAmount());
    }

    /**
     * 科目余额（截至今天的累计，subjectBalance 已按科目方向归一）。
     * <p>缺失 = 该科目一条分录都没有 = 0——余额表只回「有发生额或期初」的科目，
     * 4103/4104 在零利润或已反年结的场景下本来就不该出现。
     */
    private BigDecimal balance(String code) {
        return financeService.subjectBalance(null, null).stream()
                .filter(r -> code.equals(r.getSubjectCode()))
                .map(r -> r.getBalance() == null ? BigDecimal.ZERO : r.getBalance())
                .findFirst()
                .orElse(BigDecimal.ZERO);
    }

    private BalanceSheetRow line(BalanceSheetView view, String name) {
        return view.getRows().stream().filter(r -> name.equals(r.getName())).findFirst()
                .orElseThrow(() -> new AssertionError("资产负债表缺少行：" + name));
    }

    private LocalDate yearEnd(int year) {
        return LocalDate.of(year, 12, 31);
    }
}
