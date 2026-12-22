package com.yichen;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.finance.dto.ClosingView;
import com.yichen.finance.dto.PeriodView;
import com.yichen.finance.dto.ProfitStatementView;
import com.yichen.finance.dto.SubjectBalanceRow;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.entity.FinVoucherLine;
import com.yichen.finance.mapper.FinVoucherLineMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import com.yichen.finance.service.FinPeriodService;
import com.yichen.finance.service.FinanceService;
import com.yichen.finance.service.ProfitStatementService;
import com.yichen.finance.service.ProfitTransferService;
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
 * M33 期末结转损益（设计见 docs/profit-transfer-design.md）。
 *
 * <p>造数直接走 {@link FinanceService#post}：收入 = 借 1122 / 贷 6001，成本 = 借 6401 / 贷 1405，
 * 差异 = 借 5001 / 贷 1405。结转后 6001/6401 累计余额归零，净额进 4103 本年利润；
 * <b>5001 是成本类（在制品），不参与结转</b>——结转范围判据是「科目编码 6 开头」（M51-B 修正）。
 */
class ProfitTransferTest extends PostgresIntegrationTest {

    private static final String PREV = YearMonth.now().minusMonths(1).toString();
    private static final String PREV2 = YearMonth.now().minusMonths(2).toString();
    private static final String CURRENT = YearMonth.now().toString();

    private static final AtomicLong BIZ_ID = new AtomicLong(970000L);

    @Autowired private FinanceService financeService;
    @Autowired private FinPeriodService periodService;
    @Autowired private ProfitTransferService transferService;
    @Autowired private ProfitStatementService profitStatementService;
    @Autowired private FinVoucherMapper voucherMapper;
    @Autowired private FinVoucherLineMapper lineMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
    }

    // ------------------------------------------------------------ 1 结转分录

    @Test
    @DisplayName("结转生成正确分录：借 6001 1000 / 贷 6401 600 / 贷 4103 400（5001 不参与）")
    void transferProducesBalancedVoucher() {
        seedProfit();
        periodService.close(PREV, "结账");

        ClosingView view = transferService.transfer(PREV);
        assertEquals("POSTED", view.getClosingStatus());
        assertNotNull(view.getVoucherNo());
        assertEquals(LocalDate.of(YearMonth.parse(PREV).getYear(), YearMonth.parse(PREV).getMonthValue(),
                YearMonth.parse(PREV).lengthOfMonth()), view.getVoucherDate());
        assertEquals(3, view.getLineCount());
        assertEquals(0, new BigDecimal("1000").compareTo(view.getTotalAmount()));

        FinVoucher voucher = closingVoucher();
        assertEquals(0, voucher.getTotalDebit().compareTo(voucher.getTotalCredit()));
        List<FinVoucherLine> lines = lines(voucher.getId());
        assertEquals(3, lines.size());
        // 收入类贷方余额 → 结在借方
        assertAmount(lines, "6001", "1000", "0");
        // 费用类借方余额 → 结在贷方
        assertAmount(lines, "6401", "0", "600");
        // 5001 生产成本是在制品（成本类），不结转、不能出现在结转凭证里
        assertTrue(lines.stream().noneMatch(l -> "5001".equals(l.getSubjectCode())),
                "5001 是成本类，不该被结转");
        // 净利 400（1000 − 600）→ 贷本年利润
        assertAmount(lines, "4103", "0", "400");

        // 期间列表回填结转状态
        PeriodView row = periodService.list().stream()
                .filter(v -> PREV.equals(v.getPeriod())).findFirst().orElseThrow();
        assertEquals("POSTED", row.getClosingStatus());
        assertEquals(voucher.getDocNo(), row.getClosingVoucherNo());
    }

    // ------------------------------------------------------------ 2 4103 余额

    @Test
    @DisplayName("4103 本年利润余额 = 净利 400（贷方）；5001 在制品保留 100")
    void yearProfitBalanceAfterTransfer() {
        seedProfit();
        periodService.close(PREV, null);
        transferService.transfer(PREV);

        SubjectBalanceRow row = balance("4103");
        assertEquals("EQUITY", row.getCategory());
        assertEquals("本年利润", row.getSubjectName());
        assertEquals(0, new BigDecimal("400").compareTo(row.getBalance()),
                "4103 应为贷方 400（净利），实际 " + row.getBalance());

        // 收入/成本两个损益科目结平为 0
        assertEquals(0, BigDecimal.ZERO.compareTo(balance("6001").getBalance()));
        assertEquals(0, BigDecimal.ZERO.compareTo(balance("6401").getBalance()));
        // 5001 生产成本是在制品，结转不能把它转走（否则下期成本凭空消失）
        assertEquals(0, new BigDecimal("100").compareTo(balance("5001").getBalance()));
    }

    // ------------------------------------------------------------ 3 利润表不受污染

    @Test
    @DisplayName("结转后利润表不变：收入 1000 / 成本 600 / 净利润 400")
    void profitReportIgnoresClosingVoucher() {
        seedProfit();
        PeriodMonth pm = PeriodMonth.of(PREV);

        ProfitStatementView before = profitStatementService.build(pm.from, pm.to);
        assertEquals(0, new BigDecimal("1000").compareTo(cur(before, "REVENUE")));
        assertEquals(0, new BigDecimal("600").compareTo(cur(before, "COST")));
        assertEquals(0, new BigDecimal("400").compareTo(cur(before, "NET_PROFIT")));

        periodService.close(PREV, null);
        transferService.transfer(PREV);

        ProfitStatementView after = profitStatementService.build(pm.from, pm.to);
        assertEquals(0, new BigDecimal("1000").compareTo(cur(after, "REVENUE")),
                "结转凭证借 6001 1000，若不排除收入会被冲成 0");
        assertEquals(0, new BigDecimal("600").compareTo(cur(after, "COST")),
                "结转凭证贷 6401 600，若不排除成本会被冲成 0");
        assertEquals(0, new BigDecimal("400").compareTo(cur(after, "NET_PROFIT")),
                "结转后净利润不能归零，也不能被 5001 的在制品冲掉");
    }

    // ------------------------------------------------------------ 4 重复结转 / 反结转后重结

    @Test
    @DisplayName("重复结转 30002；反结转后可重新结转，且新凭证号不同、总数仍为 1 张")
    void duplicateTransferRejectedAndRollbackAllowsRetry() {
        seedProfit();
        periodService.close(PREV, null);
        transferService.transfer(PREV);
        String firstNo = closingVoucher().getDocNo();

        BusinessException dup = assertThrows(BusinessException.class,
                () -> transferService.transfer(PREV));
        assertEquals(30002, dup.getCode());
        assertTrue(dup.getMessage().contains("已存在结转凭证"));
        assertTrue(dup.getMessage().contains("反结转"));

        ClosingView rolledBack = transferService.rollback(PREV);
        assertEquals("NONE", rolledBack.getClosingStatus());
        assertEquals(0, countClosingVouchers());

        ClosingView again = transferService.transfer(PREV);
        assertEquals("POSTED", again.getClosingStatus());
        assertEquals(1, countClosingVouchers());
        assertNotEquals(firstNo, again.getVoucherNo());
        // 余额口径不变：重新结转仍只产生 400 净利，不会叠加
        assertEquals(0, new BigDecimal("400").compareTo(balance("4103").getBalance()));
    }

    // ------------------------------------------------------------ 5 未关账不能结转

    @Test
    @DisplayName("未关账期间结转 30002；当期也一样")
    void transferRequiresClosedPeriod() {
        seedProfit();
        BusinessException e = assertThrows(BusinessException.class, () -> transferService.transfer(PREV));
        assertEquals(30002, e.getCode());
        assertTrue(e.getMessage().contains("请先关账"));
        assertEquals(0, countClosingVouchers());

        BusinessException current = assertThrows(BusinessException.class,
                () -> transferService.transfer(CURRENT));
        assertEquals(30002, current.getCode());
    }

    // ------------------------------------------------------------ 6 无损益

    @Test
    @DisplayName("损益科目余额为 0 时 30002，且不落空凭证")
    void nothingToTransfer() {
        // 只有资产内部划转：借 1405 / 贷 1122，不碰损益科目
        post(monthDay(PREV, 5), "1405", "1122", "500");
        periodService.close(PREV, null);

        BusinessException e = assertThrows(BusinessException.class, () -> transferService.transfer(PREV));
        assertEquals(30002, e.getCode());
        assertTrue(e.getMessage().contains("无损益可结转"));
        assertEquals(0, countClosingVouchers());
    }

    // ------------------------------------------------------------ 7 只能反最近一个

    @Test
    @DisplayName("两期都结转后，只能反最近一个已结转期间")
    void onlyLatestClosingCanBeRolledBack() {
        post(monthDay(PREV2, 10), "1122", "6001", "800");
        periodService.close(PREV2, null);
        transferService.transfer(PREV2);

        seedProfit();
        periodService.close(PREV, null);
        transferService.transfer(PREV);

        BusinessException e = assertThrows(BusinessException.class,
                () -> transferService.rollback(PREV2));
        assertEquals(30002, e.getCode());
        assertTrue(e.getMessage().contains("只能反结转最近一个已结转期间"));

        assertDoesNotThrow(() -> transferService.rollback(PREV));
        assertDoesNotThrow(() -> transferService.rollback(PREV2));
    }

    // ------------------------------------------------------------ 8 结转不改变关账状态

    @Test
    @DisplayName("结转后期间仍是 CLOSED、凭证仍不可冲销；反结转后 4103 余额归零")
    void transferKeepsPeriodClosed() {
        seedProfit();
        periodService.close(PREV, null);
        transferService.transfer(PREV);

        PeriodView row = periodService.list().stream()
                .filter(v -> PREV.equals(v.getPeriod())).findFirst().orElseThrow();
        assertEquals("CLOSED", row.getStatus());
        assertTrue(row.getCanReopen());
        // 结转凭证也是真实凭证，计入期间借贷合计：原 3 张 1700 + 结转 1000 = 2700
        assertEquals(0, new BigDecimal("2700").compareTo(row.getDebitTotal()),
                "期间借方合计应含结转凭证，实际 " + row.getDebitTotal());

        transferService.rollback(PREV);
        // 反结转删掉唯一带 4103 的凭证，余额表不再返回该科目（聚合接口只回有数据的行）
        assertTrue(financeService.subjectBalance(null, null).stream()
                        .noneMatch(r -> "4103".equals(r.getSubjectCode())),
                "反结转后 4103 不应再有余额行");
        // 反结转只删结转凭证，原始凭证还在：6001 回到「贷方 1000」
        assertEquals(0, new BigDecimal("1000").compareTo(balance("6001").getBalance()));
    }

    // ------------------------------------------------------------ 辅助

    private java.math.BigDecimal cur(ProfitStatementView view, String key) {
        return view.getRows().stream().filter(r -> key.equals(r.getKey())).findFirst()
                .orElseThrow(() -> new AssertionError("利润表缺少行 " + key)).getCurrent();
    }

    /** 造数：收入 1000、成本 600、生产成本差异 100 → 净利 300 */
    private void seedProfit() {
        post(monthDay(PREV, 10), "1122", "6001", "1000");
        post(monthDay(PREV, 11), "6401", "1405", "600");
        post(monthDay(PREV, 12), "5001", "1405", "100");
    }

    private FinVoucher post(LocalDate date, String debitCode, String creditCode, String amount) {
        BigDecimal amt = new BigDecimal(amount);
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType("PERIOD_TEST2");
        req.setBizId(BIZ_ID.incrementAndGet());
        req.setVoucherDate(date);
        req.setRemark("M33 结转损益测试");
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

    private FinVoucher closingVoucher() {
        FinVoucher v = voucherMapper.selectOne(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, FinanceService.BIZ_TYPE_PERIOD_CLOSING)
                .last("LIMIT 1"));
        assertNotNull(v, "应存在结转凭证");
        return v;
    }

    private long countClosingVouchers() {
        return voucherMapper.selectCount(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, FinanceService.BIZ_TYPE_PERIOD_CLOSING));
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

    private SubjectBalanceRow balance(String code) {
        return financeService.subjectBalance(null, null).stream()
                .filter(r -> code.equals(r.getSubjectCode())).findFirst()
                .orElseThrow(() -> new AssertionError("科目余额表缺少：" + code));
    }

    private LocalDate monthDay(String period, int day) {
        YearMonth ym = YearMonth.parse(period);
        return ym.atDay(Math.min(day, ym.lengthOfMonth()));
    }

    /** 期间的首末日，避免多处重复解析 */
    private record PeriodMonth(LocalDate from, LocalDate to) {
        static PeriodMonth of(String period) {
            YearMonth ym = YearMonth.parse(period);
            return new PeriodMonth(ym.atDay(1), ym.atEndOfMonth());
        }
    }
}
