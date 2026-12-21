package com.yichen;

import com.yichen.common.BusinessException;
import com.yichen.finance.dto.PeriodView;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.service.FinPeriodService;
import com.yichen.finance.service.FinanceService;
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
 * M32 会计期间关账（设计见 docs/period-close-design.md）。
 *
 * <p>口径：无 fin_period 行 = 未关账；关账后该月禁止记账/冲销；反关账只能反最近一个已关期间且必须填原因。
 * <p>造数直接走 {@link FinanceService#post} 传指定 voucherDate——系统没有手工记账 HTTP 接口，
 * 这也是唯一能把凭证写进历史月份的方式（成本重估回填原日期走的正是同一条路径）。
 */
class FinPeriodCloseTest extends PostgresIntegrationTest {

    private static final String PREV = YearMonth.now().minusMonths(1).toString();       // 上月
    private static final String PREV2 = YearMonth.now().minusMonths(2).toString();      // 上上月
    private static final String FUTURE = YearMonth.now().plusMonths(1).toString();      // 下月

    private static final AtomicLong BIZ_ID = new AtomicLong(990000L);

    @Autowired private FinanceService financeService;
    @Autowired private FinPeriodService periodService;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
    }

    // ------------------------------------------------------------ 1/2 准入 + 反关

    @Test
    @DisplayName("关账后往该月记账被拒（30004），反关后可记账")
    void closeBlocksPostAndReopenRestores() {
        FinVoucher first = post(monthDay(PREV, 10), "100");
        assertNotNull(first.getId());

        periodService.close(PREV, "11 月账务已出报表");

        BusinessException e = assertThrows(BusinessException.class,
                () -> post(monthDay(PREV, 20), "100"));
        assertEquals(30004, e.getCode());
        assertEquals("期间 " + PREV + " 已关账，不能记账或冲销该期间的凭证", e.getMessage());

        // 未关期间不受影响
        assertNotNull(post(monthDay(YearMonth.now().toString(), null), "100").getId());

        periodService.reopen(PREV, "发现 11 月漏记一笔运费");
        assertNotNull(post(monthDay(PREV, 25), "100").getId());
    }

    // ------------------------------------------------------------ 3 幂等/重复操作

    @Test
    @DisplayName("重复关账 30002、重复反关账 30002")
    void duplicateCloseAndReopenRejected() {
        periodService.close(PREV, null);
        BusinessException closeAgain = assertThrows(BusinessException.class,
                () -> periodService.close(PREV, null));
        assertEquals(30002, closeAgain.getCode());
        assertTrue(closeAgain.getMessage().contains("已关账"));

        periodService.reopen(PREV, "测试反关");
        BusinessException reopenAgain = assertThrows(BusinessException.class,
                () -> periodService.reopen(PREV, "再反一次"));
        assertEquals(30002, reopenAgain.getCode());
        assertTrue(reopenAgain.getMessage().contains("未关账"));
    }

    // ------------------------------------------------------------ 4 未来期间

    @Test
    @DisplayName("不能关未来期间（30002），也不能关格式非法的期间（10001）")
    void cannotCloseFutureOrBadFormat() {
        BusinessException future = assertThrows(BusinessException.class,
                () -> periodService.close(FUTURE, null));
        assertEquals(30002, future.getCode());
        assertTrue(future.getMessage().contains("未来期间"));

        BusinessException bad = assertThrows(BusinessException.class,
                () -> periodService.close("2026-13", null));
        assertEquals(10001, bad.getCode());
        assertTrue(bad.getMessage().contains("yyyy-MM"));
    }

    // ------------------------------------------------------------ 5 只能反最近一个

    @Test
    @DisplayName("只能反关最近一个已关期间：先反上月，才能反上上月")
    void onlyLatestClosedPeriodCanBeReopened() {
        periodService.close(PREV2, null);
        periodService.close(PREV, null);

        BusinessException e = assertThrows(BusinessException.class,
                () -> periodService.reopen(PREV2, "想直接反上上月"));
        assertEquals(30002, e.getCode());
        assertTrue(e.getMessage().contains("只能反关最近一个已关期间"));

        periodService.reopen(PREV, "先反上月");
        assertDoesNotThrow(() -> periodService.reopen(PREV2, "再反上上月"));
    }

    // ------------------------------------------------------------ 6 冲销准入

    @Test
    @DisplayName("已关期间的凭证不能冲销（30004），未关期间冲销正常")
    void voidBlockedInClosedPeriod() {
        FinVoucher prev = post(monthDay(PREV, 5), "100");
        FinVoucher cur = post(monthDay(YearMonth.now().toString(), null), "100");

        periodService.close(PREV, null);

        BusinessException e = assertThrows(BusinessException.class,
                () -> financeService.voidVoucher(prev.getId()));
        assertEquals(30004, e.getCode());

        financeService.voidVoucher(cur.getId());
        assertEquals("VOID", financeService.detail(cur.getId()).getVoucher().getStatus());
    }

    // ------------------------------------------------------------ 7 列表统计与状态

    @Test
    @DisplayName("期间列表统计：凭证数/借贷合计与凭证一致，关账后状态与关账人落库")
    void listStatsAndCloseState() {
        post(monthDay(PREV, 5), "100");
        post(monthDay(PREV, 6), "250.5");

        PeriodView before = find(PREV);
        assertEquals("OPEN", before.getStatus());
        assertEquals(2L, before.getVoucherCount());
        assertEquals(0, new BigDecimal("350.5").compareTo(before.getDebitTotal()));
        assertEquals(0, before.getDebitTotal().compareTo(before.getCreditTotal()));
        assertFalse(before.getCanReopen());

        periodService.close(PREV, "关账验收");
        PeriodView after = find(PREV);
        assertEquals("CLOSED", after.getStatus());
        assertTrue(after.getCanReopen());
        assertNotNull(after.getClosedTime());
        // 未关账的当前月也在列表里（近 12 个月并集），且不可反关
        PeriodView current = find(YearMonth.now().toString());
        assertEquals("OPEN", current.getStatus());
    }

    // ------------------------------------------------------------ 8 反关必须填原因

    @Test
    @DisplayName("反关账不填原因 → 10001")
    void reopenRequiresReason() {
        periodService.close(PREV, null);
        BusinessException e = assertThrows(BusinessException.class,
                () -> periodService.reopen(PREV, "  "));
        assertEquals(10001, e.getCode());
        assertTrue(e.getMessage().contains("原因"));
        assertEquals("CLOSED", find(PREV).getStatus());
    }

    // ------------------------------------------------------------ 辅助

    private FinVoucher post(LocalDate date, String amount) {
        BigDecimal amt = new BigDecimal(amount);
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType("PERIOD_TEST");
        req.setBizId(BIZ_ID.incrementAndGet());
        req.setVoucherDate(date);
        req.setRemark("M32 期间关账测试");
        VoucherPostRequest.Line debit = new VoucherPostRequest.Line();
        debit.setSubjectCode("1405");
        debit.setSummary("测试借方");
        debit.setDebitAmount(amt);
        VoucherPostRequest.Line credit = new VoucherPostRequest.Line();
        credit.setSubjectCode("2202");
        credit.setSummary("测试贷方");
        credit.setCreditAmount(amt);
        req.setLines(List.of(debit, credit));
        return financeService.post(req);
    }

    private LocalDate monthDay(String period, Integer day) {
        YearMonth ym = YearMonth.parse(period);
        int d = day == null ? 1 : Math.min(day, ym.lengthOfMonth());
        return ym.atDay(d);
    }

    private PeriodView find(String period) {
        return periodService.list().stream()
                .filter(v -> period.equals(v.getPeriod()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("期间不在列表中：" + period));
    }
}
