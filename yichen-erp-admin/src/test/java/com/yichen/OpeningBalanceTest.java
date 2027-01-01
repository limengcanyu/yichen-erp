package com.yichen;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.finance.dto.OpeningBalanceRequest;
import com.yichen.finance.dto.OpeningBalanceView;
import com.yichen.finance.dto.ProfitStatementView;
import com.yichen.finance.dto.SubjectBalanceRow;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.mapper.FinVoucherMapper;
import com.yichen.finance.service.ProfitStatementService;
import com.yichen.finance.service.FinPeriodService;
import com.yichen.finance.service.FinanceService;
import com.yichen.finance.service.OpeningBalanceService;
import com.yichen.framework.config.TenantContext;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M34 期初余额录入（设计见 docs/opening-balance-design.md）。
 *
 * <p>期初 = 一张 biz_type = OPENING、biz_id = 0 的普通凭证，日期 = 启用期间首日 - 1 天。
 * 口径：只允许资产/负债/所有者权益（禁损益类）、一行只填一边、借贷必须相等、
 * 关账期间也允许录（期初日期必然落在启用期之前）。
 */
class OpeningBalanceTest extends PostgresIntegrationTest {

    private static final String PREV = YearMonth.now().minusMonths(1).toString();
    private static final String CURRENT = YearMonth.now().toString();
    private static final AtomicLong BIZ_ID = new AtomicLong(980000L);

    @Autowired private OpeningBalanceService openingService;
    @Autowired private FinanceService financeService;
    @Autowired private FinPeriodService periodService;
    @Autowired private ProfitStatementService profitStatementService;
    @Autowired private FinVoucherMapper voucherMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
    }

    // ------------------------------------------------------------ 1 正常录入

    @Test
    @DisplayName("录入 4 个科目借贷各 100 万：生成 1 张 OPENING 凭证、日期为启用期首日-1、bizId=0")
    void saveProducesOpeningVoucher() {
        OpeningBalanceView view = openingService.save(req(CURRENT,
                line("1001", "300000", null),
                line("1002", "700000", null),
                line("2202", null, "200000"),
                line("4103", null, "800000")));

        assertTrue(view.isExists());
        assertEquals(CURRENT, view.getPeriod());
        assertEquals(YearMonth.parse(CURRENT).atDay(1).minusDays(1), view.getVoucherDate());
        assertEquals(4, view.getLineCount());
        assertEquals(0, new BigDecimal("1000000").compareTo(view.getTotalAmount()));
        assertEquals(4, view.getLines().size());

        FinVoucher voucher = openingVoucher();
        assertNotNull(voucher);
        assertEquals("OPENING", voucher.getBizType());
        assertEquals(0L, voucher.getBizId());
        assertEquals("期初-" + CURRENT, voucher.getBizNo());
        assertEquals("POSTED", voucher.getStatus());
        assertEquals(0, voucher.getTotalDebit().compareTo(voucher.getTotalCredit()));
    }

    // ------------------------------------------------------------ 2 借贷不等

    @Test
    @DisplayName("借贷不等 → 30003，文案带差额，且不落凭证")
    void unbalancedRejected() {
        BusinessException e = assertThrows(BusinessException.class, () -> openingService.save(req(CURRENT,
                line("1001", "1000", null),
                line("2202", null, "800"))));
        assertEquals(30003, e.getCode());
        assertTrue(e.getMessage().contains("差额"), e.getMessage());
        assertEquals(0, countOpeningVouchers());
    }

    // ------------------------------------------------------------ 3 损益类科目

    @Test
    @DisplayName("损益类科目（6001 收入 / 6401 成本）不允许录期初 → 10001")
    void profitAndLossSubjectRejected() {
        BusinessException income = assertThrows(BusinessException.class, () -> openingService.save(req(CURRENT,
                line("1122", "1000", null),
                line("6001", null, "1000"))));
        assertEquals(10001, income.getCode());
        assertTrue(income.getMessage().contains("损益类科目不允许录入期初余额"));
        assertTrue(income.getMessage().contains("6001"));

        BusinessException expense = assertThrows(BusinessException.class, () -> openingService.save(req(CURRENT,
                line("6401", "1000", null),
                line("2202", null, "1000"))));
        assertEquals(10001, expense.getCode());
        assertEquals(0, countOpeningVouchers());
    }

    // ------------------------------------------------------------ 4/5/6 行级校验

    @Test
    @DisplayName("同一行借贷同时填 → 10001；同一科目两行 → 10001；全 0 与空行 → 10001")
    void lineLevelValidation() {
        BusinessException both = assertThrows(BusinessException.class, () -> openingService.save(req(CURRENT,
                line("1001", "100", "100"),
                line("2202", null, "0"))));
        assertEquals(10001, both.getCode());
        assertTrue(both.getMessage().contains("只能填一边"));

        BusinessException dup = assertThrows(BusinessException.class, () -> openingService.save(req(CURRENT,
                line("1001", "100", null),
                line("1001", null, "100"))));
        assertEquals(10001, dup.getCode());
        assertTrue(dup.getMessage().contains("重复录入"));

        BusinessException zero = assertThrows(BusinessException.class, () -> openingService.save(req(CURRENT,
                line("1001", "0", "0"),
                line("2202", null, "0"))));
        assertEquals(10001, zero.getCode());
        assertTrue(zero.getMessage().contains("借贷均为 0"));

        BusinessException empty = assertThrows(BusinessException.class, () -> openingService.save(req(CURRENT)));
        assertEquals(10001, empty.getCode());
        assertEquals(0, countOpeningVouchers());
    }

    // ------------------------------------------------------------ 7 重建

    @Test
    @DisplayName("重复保存 = 整体重建：旧凭证逻辑删除、只会剩 1 张有效、凭证号不重号")
    void resaveRebuilds() {
        openingService.save(req(CURRENT, line("1001", "500", null), line("2202", null, "500")));
        String firstNo = openingVoucher().getDocNo();

        OpeningBalanceView second = openingService.save(req(CURRENT,
                line("1002", "800", null),
                line("2202", null, "800")));

        assertEquals(1, countOpeningVouchers(), "有效期初凭证只能有 1 张");
        assertNotEquals(firstNo, second.getVoucherNo());
        assertEquals(2, second.getLineCount());
        assertEquals("1002", second.getLines().get(0).getSubjectCode());
        // 旧分录也一起逻辑删除：按旧凭证 id 查不到有效分录
        Integer oldLines = jdbc.queryForObject(
                "SELECT COUNT(*) FROM fin_voucher_line WHERE deleted = FALSE AND voucher_id = "
                        + "(SELECT id FROM fin_voucher WHERE biz_type = 'OPENING' AND deleted = TRUE LIMIT 1)",
                Integer.class);
        assertEquals(0, oldLines, "旧凭证的分录必须一并逻辑删除");
    }

    // ------------------------------------------------------------ 8 余额表三段式

    @Test
    @DisplayName("余额表三段式：期初 1000 + 本期借 200 贷 50 = 期末 1150")
    void subjectBalanceThreeSections() {
        openingService.save(req(CURRENT, line("1405", "1000", null), line("2202", null, "1000")));

        // 利润表拒绝「截止日晚于今天」，所以不能取月末（今天可能还没到月末）
        LocalDate to = LocalDate.now();
        LocalDate from = to.withDayOfMonth(1);
        post(bizDay(4), "1405", "2202", "200");
        post(bizDay(5), "2202", "1405", "50");

        SubjectBalanceRow stock = balance(from, to, "1405");
        assertEquals(0, new BigDecimal("1000").compareTo(stock.getOpeningBalance()),
                "期初余额应为 1000，实际 " + stock.getOpeningBalance());
        assertEquals(0, new BigDecimal("200").compareTo(stock.getDebitTotal()));
        assertEquals(0, new BigDecimal("50").compareTo(stock.getCreditTotal()));
        assertEquals(0, new BigDecimal("1150").compareTo(stock.getBalance()),
                "期末余额应为 1000 + 200 - 50 = 1150，实际 " + stock.getBalance());

        SubjectBalanceRow payable = balance(from, to, "2202");
        assertEquals(0, new BigDecimal("1000").compareTo(payable.getOpeningBalance()));
        assertEquals(0, new BigDecimal("1150").compareTo(payable.getBalance()));

        // 只有期初、本期无发生的科目也必须出行（否则期初列没有行可放）
        assertTrue(financeService.subjectBalance(from, to).stream()
                        .anyMatch(r -> "1405".equals(r.getSubjectCode())),
                "只有期初余额的科目也要出现在余额表");
        // from 为 null 时没有起点，期初一律 0
        assertEquals(0, BigDecimal.ZERO.compareTo(
                financeService.subjectBalance(null, to).stream()
                        .filter(r -> "1405".equals(r.getSubjectCode())).findFirst().orElseThrow()
                        .getOpeningBalance()));
    }

    // ------------------------------------------------------------ 9 不影响利润表

    @Test
    @DisplayName("期初不影响利润表：录期初前后 revenue / cost / 净利润完全不变")
    void openingDoesNotPolluteProfitReport() {
        // 利润表拒绝「截止日晚于今天」，所以不能取月末（今天可能还没到月末）
        LocalDate to = LocalDate.now();
        LocalDate from = to.withDayOfMonth(1);
        post(bizDay(2), "1122", "6001", "1000");
        post(bizDay(3), "6401", "1405", "600");

        ProfitStatementView before = profitStatementService.build(from, to);
        openingService.save(req(CURRENT, line("1001", "3000", null), line("2202", null, "3000")));
        ProfitStatementView after = profitStatementService.build(from, to);

        for (int i = 0; i < before.getRows().size(); i++) {
            assertEquals(0, before.getRows().get(i).getCurrent().compareTo(after.getRows().get(i).getCurrent()),
                    "期初不应影响利润表行「" + before.getRows().get(i).getName() + "」");
        }
        assertEquals(0, new BigDecimal("1000").compareTo(cur(after, "REVENUE")));
        assertEquals(0, new BigDecimal("600").compareTo(cur(after, "COST")));
        assertEquals(0, new BigDecimal("400").compareTo(cur(after, "NET_PROFIT")));
    }

    // ------------------------------------------------------------ 10 已关账期间仍可录

    @Test
    @DisplayName("期初日期所在的上一期已关账时，期初仍可录入（OPENING 在关账豁免白名单里）")
    void openingAllowedIntoClosedPeriod() {
        periodService.close(PREV, "上月已结账");

        OpeningBalanceView view = openingService.save(req(CURRENT,
                line("1001", "2000", null),
                line("2202", null, "2000")));

        assertTrue(view.isExists());
        assertEquals(YearMonth.parse(PREV).atEndOfMonth(), view.getVoucherDate());
        FinVoucher voucher = openingVoucher();
        assertEquals("POSTED", voucher.getStatus());
        // 关账状态没被改动
        assertTrue(periodService.list().stream()
                .anyMatch(v -> PREV.equals(v.getPeriod()) && "CLOSED".equals(v.getStatus())));
    }

    // ------------------------------------------------------------ 辅助

    private OpeningBalanceRequest req(String period, OpeningBalanceRequest.Line... lines) {
        OpeningBalanceRequest req = new OpeningBalanceRequest();
        req.setPeriod(period);
        List<OpeningBalanceRequest.Line> list = new ArrayList<>(List.of(lines));
        req.setLines(list);
        return req;
    }

    private OpeningBalanceRequest.Line line(String code, String debit, String credit) {
        OpeningBalanceRequest.Line l = new OpeningBalanceRequest.Line();
        l.setSubjectCode(code);
        l.setDebitAmount(debit == null ? null : new BigDecimal(debit));
        l.setCreditAmount(credit == null ? null : new BigDecimal(credit));
        return l;
    }

    private FinVoucher openingVoucher() {
        return voucherMapper.selectOne(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, "OPENING").last("LIMIT 1"));
    }

    private long countOpeningVouchers() {
        return voucherMapper.selectCount(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, "OPENING"));
    }

    /**
     * 本期业务日期：本月第 {@code dayOfMonth} 天，<b>但不晚于今天</b>。
     *
     * <p>为什么必须夹到今天：区间右端是今天（利润表拒绝未来截止日），今天若正好是月初 1 号，
     * {@code from.plusDays(4)} 直接落到区间外，本期发生额全成 0——2027-01-01 实跑就是这么红的。</p>
     */
    private LocalDate bizDay(int dayOfMonth) {
        LocalDate d = YearMonth.now().atDay(1).plusDays(dayOfMonth - 1L);
        return d.isAfter(LocalDate.now()) ? LocalDate.now() : d;
    }

    private SubjectBalanceRow balance(LocalDate from, LocalDate to, String code) {
        return financeService.subjectBalance(from, to).stream()
                .filter(r -> code.equals(r.getSubjectCode())).findFirst()
                .orElseThrow(() -> new AssertionError("余额表缺少科目 " + code));
    }

    private void post(LocalDate date, String debitCode, String creditCode, String amount) {
        BigDecimal amt = new BigDecimal(amount);
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType("OPENING_TEST");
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
    private BigDecimal cur(ProfitStatementView view, String key) {
        return view.getRows().stream().filter(r -> key.equals(r.getKey())).findFirst()
                .orElseThrow(() -> new AssertionError("利润表缺少行 " + key)).getCurrent();
    }

}
