package com.yichen;

import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.constant.VoucherBizType;
import com.yichen.finance.dto.GeneralLedgerMonthView;
import com.yichen.finance.dto.GeneralLedgerView;
import com.yichen.finance.dto.LedgerRowView;
import com.yichen.finance.dto.LedgerView;
import com.yichen.finance.dto.SubjectBalanceRow;
import com.yichen.finance.dto.SubjectOptionView;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinAccount;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.entity.FinVoucherLine;
import com.yichen.finance.mapper.FinAccountMapper;
import com.yichen.finance.mapper.FinVoucherLineMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import com.yichen.finance.service.FinanceService;
import com.yichen.finance.service.LedgerService;
import com.yichen.framework.config.TenantContext;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 科目明细账 + 总账（M74，{@code docs/general-ledger-design.md}）。
 *
 * <p>锁的是五件事：<b>期初与滚动余额</b>（例 1~2）、<b>与科目余额表的勾稽不变量</b>（例 3）、
 * <b>方向与含下级</b>（例 4~6）、<b>VOID / 结转 / 未映射科目的口径</b>（例 7~9）、
 * <b>总账补空月与未结标记</b>（例 10~13），以及边界与字典（例 14~20）。</p>
 *
 * <p>造数走真实记账路径 {@code FinanceService.post}（借贷平衡、期间准入都过一遍），
 * 只有「未映射科目」必须直接插表——{@code post} 会以「科目不存在」拒掉，而这里要验证的正是
 * 「科目被删了、分录还在」这种历史数据的可查性。</p>
 *
 * <p><b>日期全部相对 {@code LocalDate.now()} 计算</b>，不写死 2026-12：写死会在跨月/跨年后失效。
 * {@code fin_account} 在基类 KEEP 清单里（跨用例不清），所以本类造的子科目必须在 {@code @AfterEach}
 * 物理删除，否则 {@code ChartOfAccountsTest} 的科目数几何断言会多 1（AGENTS.md 坑 74）。</p>
 */
class LedgerTest extends PostgresIntegrationTest {

    /** 种子科目（Flyway 灌入，KEEP 不清）：库存现金/银行存款都是 ASSET，应付账款是 LIABILITY，主营业务收入是 INCOME */
    private static final String CASH = "1001";
    private static final String BANK = "1002";
    private static final String PAYABLE = "2202";
    private static final String INCOME = "6001";
    private static final String EXPENSE = "6401";

    /** 含下级测试造的子科目（必须是种子科目的前缀） */
    private static final String CHILD_CODE = "100201";
    /** 未映射科目（不在 fin_account 里） */
    private static final String UNMAPPED = "6998";

    private static final Long CHILD_ACCOUNT_ID = 887001L;

    @Autowired private LedgerService ledgerService;
    @Autowired private FinanceService financeService;
    @Autowired private FinAccountMapper accountMapper;
    @Autowired private FinVoucherMapper voucherMapper;
    @Autowired private FinVoucherLineMapper voucherLineMapper;

    private final AtomicLong bizSeq = new AtomicLong(887000L);

    /** 时间线（全部相对今天，避免写死日期） */
    private LocalDate dOpening;
    private LocalDate dMid;
    private LocalDate dRecent;
    private LocalDate dFuture;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(1L, null, List.of(
                        new SimpleGrantedAuthority("fin:report"),
                        new SimpleGrantedAuthority("fin:voucher"))));

        LocalDate today = LocalDate.now();
        YearMonth thisMonth = YearMonth.from(today);
        // 三个月前（期初来源）
        dOpening = thisMonth.minusMonths(3).atDay(10);
        // 两个月前
        dMid = thisMonth.minusMonths(2).atDay(10);
        // 本月内、且一定不晚于今天
        dRecent = thisMonth.atDay(1);
        // 未来
        dFuture = today.plusDays(10);
    }

    @AfterEach
    void tearDown() {
        // fin_account 在 KEEP 清单里，造的子科目必须物理删掉，否则污染 ChartOfAccountsTest 的科目数断言
        jdbc.update("DELETE FROM fin_account WHERE code = ?", CHILD_CODE);
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- 期初与滚动余额

    @Test
    @DisplayName("1 期初 = from 之前的累计，首行余额 = 期初 + 本笔")
    void openingAndFirstRow() {
        post(dOpening, "MANUAL_ADJUST", CASH, INCOME, "100");
        post(dMid, "MANUAL_ADJUST", CASH, INCOME, "50");
        post(dRecent, "MANUAL_ADJUST", INCOME, CASH, "30");

        LedgerView view = ledgerService.detail(CASH, dMid.withDayOfMonth(1), LocalDate.now(), false);

        assertAmount("100", view.getOpeningBalance(), "期初应只含 dOpening 那笔");
        assertEquals("借", view.getOpeningDirection());
        assertEquals(2, view.getRows().size());
        assertAmount("150", view.getRows().get(0).getBalance(), "首行 = 期初 100 + 借 50");
        assertAmount("120", view.getRows().get(1).getBalance(), "次行 = 150 − 贷 30");
        assertAmount("120", view.getClosingBalance(), "期末");
        assertEquals("借", view.getClosingDirection());
    }

    @Test
    @DisplayName("2 三笔借贷交替逐行滚动，本期合计与期末自洽")
    void rollingBalance() {
        post(dMid, "MANUAL_ADJUST", BANK, INCOME, "1000");
        post(dMid.plusDays(1), "MANUAL_ADJUST", INCOME, BANK, "300");
        post(dMid.plusDays(2), "MANUAL_ADJUST", BANK, INCOME, "200");

        LedgerView view = ledgerService.detail(BANK, dMid.withDayOfMonth(1), dMid.plusDays(5), false);

        assertEquals(3, view.getTotalRows());
        assertEquals("0.0000", view.getOpeningBalance().toPlainString());
        assertAmount("1000", view.getRows().get(0).getBalance(), "第 1 笔");
        assertAmount("700", view.getRows().get(1).getBalance(), "第 2 笔借 1000 贷 300");
        assertAmount("900", view.getRows().get(2).getBalance(), "第 3 笔再借 200");
        assertAmount("1200", view.getPeriodDebit(), "本期借方合计");
        assertAmount("300", view.getPeriodCredit(), "本期贷方合计");
        assertAmount("900", view.getClosingBalance(), "期末 = 1200 − 300");
    }

    // ---------------------------------------------------------------- 勾稽

    @Test
    @DisplayName("3 明细账期末 == 科目余额表期末（贷方科目要按方向换算）")
    void closingMatchesSubjectBalance() {
        post(dMid, "MANUAL_ADJUST", CASH, INCOME, "100");
        post(dMid.plusDays(3), "MANUAL_ADJUST", INCOME, CASH, "40");

        LocalDate from = dMid.withDayOfMonth(1);
        LocalDate to = dMid.plusDays(10);

        LedgerView cashLedger = ledgerService.detail(CASH, from, to, false);
        LedgerView incomeLedger = ledgerService.detail(INCOME, from, to, false);

        assertAmount(alignedBalance(CASH, from, to), cashLedger.getClosingBalance(), "借方科目：直接相等");
        // 6001 是 INCOME（贷方科目）：余额表与明细账同为「贷−借」口径，所以也是直接相等
        assertAmount(alignedBalance(INCOME, from, to), incomeLedger.getClosingBalance(), "贷方科目：同为按方向的正数");
        assertAmount("60", incomeLedger.getClosingBalance(), "收入科目发生 100 借 / 40 贷 → 贷方余额 60");
        assertEquals("贷", incomeLedger.getClosingDirection());
    }

    // ---------------------------------------------------------------- 方向与含下级

    @Test
    @DisplayName("4 方向：资产科目贷方余额 → 负数 +「贷」；负债科目借方余额 → 负数 +「借」")
    void directionFollowsCategory() {
        post(dMid, "MANUAL_ADJUST", INCOME, CASH, "80");
        post(dMid, "MANUAL_ADJUST", PAYABLE, EXPENSE, "60");

        LedgerView cash = ledgerService.detail(CASH, dMid.withDayOfMonth(1), dMid.plusDays(5), false);
        LedgerView payable = ledgerService.detail(PAYABLE, dMid.withDayOfMonth(1), dMid.plusDays(5), false);

        assertAmount("-80", cash.getClosingBalance(), "资产科目贷方余额 → 按方向为负");
        assertEquals("贷", cash.getClosingDirection());
        assertEquals("贷", cash.getRows().get(0).getDirection(), "行级方向同样要翻");

        assertAmount("-60", payable.getClosingBalance(), "负债科目借方余额 → 按方向为负（贷−借 = −60）");
        assertEquals("借", payable.getClosingDirection(), "负债科目借方余额 → 借");
    }

    @Test
    @DisplayName("5 余额为 0 → 方向「平」")
    void directionFlatWhenZero() {
        post(dMid, "MANUAL_ADJUST", CASH, INCOME, "70");
        post(dMid, "MANUAL_ADJUST", INCOME, CASH, "70");

        LedgerView view = ledgerService.detail(CASH, dMid.withDayOfMonth(1), dMid.plusDays(5), false);

        assertAmount("0", view.getClosingBalance());
        assertEquals("平", view.getClosingDirection());
        assertEquals("平", view.getRows().get(1).getDirection());
    }

    @Test
    @DisplayName("6 含下级：父码 1002 收纳子码 100201 的金额，关掉则不收纳")
    void includeChildrenAggregatesSubCodes() {
        childAccount();
        post(dMid, "MANUAL_ADJUST", BANK, INCOME, "100");
        post(dMid, "MANUAL_ADJUST", CHILD_CODE, INCOME, "40");

        LedgerView withChildren = ledgerService.detail(BANK, dMid.withDayOfMonth(1), dMid.plusDays(5), true);
        LedgerView exactOnly = ledgerService.detail(BANK, dMid.withDayOfMonth(1), dMid.plusDays(5), false);

        assertEquals(List.of(CHILD_CODE), withChildren.getChildCodes());
        assertAmount("140", withChildren.getClosingBalance(), "含下级要算上子码的 40");
        assertEquals(2, withChildren.getTotalRows(), "子码行也要出现，行内科目列负责区分");

        assertAmount("100", exactOnly.getClosingBalance(), "不含下级只算父码自身");
        assertEquals(1, exactOnly.getTotalRows());
        assertTrue(exactOnly.getChildCodes().isEmpty());
    }

    // ---------------------------------------------------------------- VOID / 结转 / 未映射

    @Test
    @DisplayName("7 VOID 凭证不计入行数、不影响余额")
    void voidVoucherExcluded() {
        FinVoucher keep = post(dMid, "MANUAL_ADJUST", CASH, INCOME, "100");
        FinVoucher voided = post(dMid.plusDays(1), "MANUAL_ADJUST", CASH, INCOME, "500");
        // 造数直改 status：M131 的 D1 守卫已禁止裸冲销带业务载体的凭证（MANUAL_ADJUST 在列），
        // 本用例要的是「VOID 行不被账簿计入」这个既成事实，不是「冲销动作怎么走」
        jdbc.update("UPDATE fin_voucher SET status = 'VOID' WHERE id = ?", voided.getId());

        LedgerView view = ledgerService.detail(CASH, dMid.withDayOfMonth(1), dMid.plusDays(5), false);

        assertEquals(1, view.getTotalRows(), "VOID 那张不能出现在明细里");
        assertAmount("100", view.getClosingBalance(), "余额不能把 VOID 算进来");
        assertEquals(keep.getDocNo(), view.getRows().get(0).getDocNo());
        assertFalse(view.getRows().stream().anyMatch(r -> voided.getDocNo().equals(r.getDocNo())));
    }

    @Test
    @DisplayName("8 期末结转凭证必须计入明细账（只有利润表才排除结转）")
    void periodClosingVoucherIncluded() {
        post(dMid, FinanceService.BIZ_TYPE_PERIOD_CLOSING, INCOME, CASH, "900");

        LedgerView view = ledgerService.detail(INCOME, dMid.withDayOfMonth(1), dMid.plusDays(5), false);

        assertEquals(1, view.getTotalRows(), "结转分录必须能在明细账里看见");
        assertEquals("期末结转", view.getRows().get(0).getBizTypeName(), "业务类型中文名要命中字典");
        // 结转是「借 6001」，收入科目按方向（贷−借）变负，方向翻成「借」
        assertAmount("-900", view.getClosingBalance());
        assertEquals("借", view.getClosingDirection());
    }

    @Test
    @DisplayName("9 未映射科目：名称回退分录的 subject_name，category 为空按借方方向")
    void unmappedSubjectFallsBack() {
        rawLine(dMid, UNMAPPED, "测试未映射科目", "123.4567");

        LedgerView view = ledgerService.detail(UNMAPPED, dMid.withDayOfMonth(1), dMid.plusDays(5), false);

        assertEquals("测试未映射科目", view.getSubjectName());
        assertNull(view.getCategory(), "科目表里没有 → category 必须为空");
        assertEquals("借", view.getClosingDirection(), "category 为空时按借方处理");
        assertAmount("123.4567", view.getClosingBalance());
    }

    // ---------------------------------------------------------------- 总账

    @Test
    @DisplayName("10 总账补空月：区间内每个自然月都出行，无发生额月份借/贷 0、张数 0、余额不变")
    void generalFillsEmptyMonths() {
        YearMonth m0 = YearMonth.from(dOpening);
        YearMonth m2 = YearMonth.from(dRecent);
        post(dOpening, "MANUAL_ADJUST", CASH, INCOME, "300");
        post(dRecent, "MANUAL_ADJUST", CASH, INCOME, "200");

        GeneralLedgerView view = ledgerService.general(CASH, m0.atDay(1), LocalDate.now(), false);

        List<String> months = view.getMonths().stream().map(GeneralLedgerMonthView::getMonth).toList();
        assertTrue(months.contains(m0.toString()), "起始月必须在");
        assertTrue(months.contains(m2.toString()), "当月必须在");
        assertEquals(4, months.size(), "dOpening 在三个月前 → m0 / m1 / m2 / m3（本月）共 4 个月，两个月无发生额也要出");

        GeneralLedgerMonthView empty = month(view, m0.plusMonths(1).toString());
        assertAmount("0", empty.getDebit());
        assertAmount("0", empty.getCredit());
        assertEquals(0, empty.getVoucherCount());
        assertEquals(0, month(view, m0.plusMonths(2).toString()).getVoucherCount(), "第二个月同样无发生额");
        assertAmount(month(view, m0.toString()).getClosingBalance(), empty.getClosingBalance(), "空月余额 = 上月月末");

        assertAmount("500", view.getClosingBalance(), "首月 300 + 本月 200");
        assertAmount("500", view.getTotalDebit());
    }

    @Test
    @DisplayName("11 总账逐月闭合：本月月末 == 下月月初")
    void generalMonthsClose() {
        YearMonth m0 = YearMonth.from(dOpening);
        post(dOpening, "MANUAL_ADJUST", BANK, INCOME, "100");
        post(dRecent, "MANUAL_ADJUST", INCOME, BANK, "30");

        GeneralLedgerView view = ledgerService.general(BANK, m0.atDay(1), LocalDate.now(), false);

        for (int i = 0; i < view.getMonths().size() - 1; i++) {
            GeneralLedgerMonthView cur = view.getMonths().get(i);
            GeneralLedgerMonthView next = view.getMonths().get(i + 1);
            assertAmount(cur.getClosingBalance(), next.getOpeningBalance(),
                    cur.getMonth() + " 的月末必须等于 " + next.getMonth() + " 的月初");
            assertAmount(cur.getOpeningBalance().add(cur.getDebit()).subtract(cur.getCredit()),
                    cur.getClosingBalance(), cur.getMonth() + " 月内闭合");
        }
        assertAmount("70", view.getClosingBalance());
    }

    @Test
    @DisplayName("12 总账期末 == 明细账期末（同区间）")
    void generalMatchesDetail() {
        YearMonth m0 = YearMonth.from(dOpening);
        post(dOpening, "MANUAL_ADJUST", CASH, INCOME, "600");
        post(dRecent, "MANUAL_ADJUST", INCOME, CASH, "150");

        LocalDate from = m0.atDay(1);
        LocalDate to = LocalDate.now();
        GeneralLedgerView general = ledgerService.general(CASH, from, to, false);
        LedgerView detail = ledgerService.detail(CASH, general.getFrom(), general.getTo(), false);

        assertAmount(detail.getClosingBalance(), general.getClosingBalance(), "总账与明细账期末必须相等");
        assertAmount(detail.getPeriodDebit(), general.getTotalDebit(), "借方合计也要相等");
        assertAmount(detail.getPeriodCredit(), general.getTotalCredit(), "贷方合计也要相等");
    }

    @Test
    @DisplayName("13 未结月份：to 落在本月 → 最后一行 partial=true、asOf=今天；历史月 partial=false")
    void generalMarksPartialMonth() {
        YearMonth m0 = YearMonth.from(dOpening);
        post(dOpening, "MANUAL_ADJUST", CASH, INCOME, "100");

        GeneralLedgerView view = ledgerService.general(CASH, m0.atDay(1), LocalDate.now(), false);

        assertEquals(LocalDate.now(), view.getAsOf());
        GeneralLedgerMonthView last = view.getMonths().get(view.getMonths().size() - 1);
        assertEquals(YearMonth.from(LocalDate.now()).toString(), last.getMonth());
        assertTrue(last.getPartial(), "当月还没结束，必须标未结");
        assertFalse(month(view, m0.toString()).getPartial(), "历史月不该标未结");
    }

    // ---------------------------------------------------------------- 边界与字典

    @Test
    @DisplayName("14 from 为空时期初一律 0（与 subjectBalance 同语义）")
    void nullFromMeansZeroOpening() {
        post(dOpening, "MANUAL_ADJUST", CASH, INCOME, "100");

        LedgerView view = ledgerService.detail(CASH, null, LocalDate.now(), false);

        assertEquals("0.0000", view.getOpeningBalance().toPlainString());
        assertAmount("100", view.getClosingBalance());
        assertEquals(ledgerService.detail(CASH, null, LocalDate.now(), false).getTotalRows(), view.getTotalRows());
    }

    @Test
    @DisplayName("15 排序稳定：同一天多张凭证按 doc_no 升序，不依赖 id")
    void stableOrdering() {
        LocalDate day = dMid;
        FinVoucher first = post(day, "MANUAL_ADJUST", CASH, INCOME, "10");
        FinVoucher second = post(day, "MANUAL_ADJUST", CASH, INCOME, "20");
        FinVoucher third = post(day, "MANUAL_ADJUST", CASH, INCOME, "30");

        LedgerView view = ledgerService.detail(CASH, day, day, false);

        List<String> docNos = view.getRows().stream().map(LedgerRowView::getDocNo).toList();
        assertEquals(List.of(first.getDocNo(), second.getDocNo(), third.getDocNo()), docNos);
        assertEquals(docNos.stream().sorted().toList(), docNos, "凭证号必须升序");
        assertAmount("60", view.getClosingBalance());
    }

    @Test
    @DisplayName("16 科目既不在科目表也无任何分录 → 10004；科目被删但有分录 → 正常返回")
    void missingSubject() {
        BusinessException ex = assertThrows(BusinessException.class,
                () -> ledgerService.detail("8888", null, LocalDate.now(), false));
        assertEquals(ErrorCode.NOT_FOUND.getCode(), ex.getCode());

        rawLine(dMid, UNMAPPED, "测试未映射科目", "10");
        LedgerView view = ledgerService.detail(UNMAPPED, null, LocalDate.now(), false);
        assertEquals(1, view.getTotalRows());
    }

    @Test
    @DisplayName("17 行数上限守卫：等于上限通过、超一条抛 10001（不造两万行）")
    void maxRowsGuard() {
        ledgerService.assertWithinLimit(20000L);
        BusinessException ex = assertThrows(BusinessException.class,
                () -> ledgerService.assertWithinLimit(20001L));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("20000"), ex.getMessage());
    }

    @Test
    @DisplayName("18 字典覆盖库里出现过的全部 bizType，未知 code 回退原码")
    void bizTypesCoverDatabase() {
        post(dMid, "MANUAL_ADJUST", CASH, INCOME, "10");
        post(dMid, "INVENTORY_IMPAIRMENT", EXPENSE, CASH, "10");

        List<String> codes = jdbc.queryForList(
                "SELECT DISTINCT biz_type FROM fin_voucher WHERE deleted = FALSE AND biz_type IS NOT NULL",
                String.class);
        assertFalse(codes.isEmpty(), "至少要有造出来的两类");

        for (String code : codes) {
            String label = VoucherBizType.labelOf(code);
            assertNotNull(label, code + " 必须有中文名");
            assertFalse(code.equals(label), "bizType " + code + " 在字典里查不到中文名（VoucherBizType 漏项）");
        }
        // 8 项里的两个关键缺口（前端 BIZ_LABELS 曾漏掉的真机在用类型）
        assertEquals("库存修正", VoucherBizType.labelOf("MANUAL_ADJUST"));
        assertEquals("序列号处置", VoucherBizType.labelOf("INV_SERIAL_DISPOSAL"));
        assertEquals("UNKNOWN_TYPE", VoucherBizType.labelOf("UNKNOWN_TYPE"), "未知 code 必须回退原码");
    }

    @Test
    @DisplayName("19 to 之后还有分录：futureCount / futureDebit 要报出来，且不影响本期余额")
    void futureRowsReported() {
        post(dMid, "MANUAL_ADJUST", CASH, INCOME, "100");
        post(dFuture, "MANUAL_ADJUST", CASH, INCOME, "500");

        LedgerView view = ledgerService.detail(CASH, dMid.withDayOfMonth(1), dMid.plusDays(5), false);

        assertEquals(1, view.getFutureCount(), "未来凭证要单独计数");
        assertAmount("500", view.getFutureDebit());
        assertAmount("0", view.getFutureCredit());
        assertAmount("100", view.getClosingBalance(), "未来凭证不能进本期余额");
        assertEquals(1, view.getTotalRows());

        // to 为空时不限，未来凭证进正文，提示为 0
        LedgerView all = ledgerService.detail(CASH, null, null, false);
        assertEquals(0, all.getFutureCount());
        assertAmount("600", all.getClosingBalance());
    }

    @Test
    @DisplayName("20 科目列表：返回全部种子科目（含停用），数量与科目表未删行数一致")
    void subjectsIncludeAll() {
        childAccount();
        jdbc.update("UPDATE fin_account SET status = 'DISABLED' WHERE code = ?", CHILD_CODE);

        List<SubjectOptionView> subjects = ledgerService.subjects();
        Long expected = jdbc.queryForObject("SELECT COUNT(*) FROM fin_account WHERE deleted = FALSE", Long.class);

        assertEquals(expected.intValue(), subjects.size());
        assertTrue(subjects.stream().anyMatch(s -> CHILD_CODE.equals(s.getCode()) && "DISABLED".equals(s.getStatus())),
                "停用科目也要能选（历史账要能查）");
        assertTrue(subjects.stream().anyMatch(s -> INCOME.equals(s.getCode())), "损益类科目必须在列表里");
    }

    // ---------------------------------------------------------------- 辅助

    /** 走真实记账路径造一张凭证：借 debitCode / 贷 creditCode */
    private FinVoucher post(LocalDate date, String bizType, String debitCode, String creditCode, String amount) {
        BigDecimal value = new BigDecimal(amount).setScale(4, java.math.RoundingMode.HALF_UP);
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(bizType);
        req.setBizId(bizSeq.incrementAndGet());
        req.setBizNo("LEDGER-T-" + req.getBizId());
        req.setVoucherDate(date);

        VoucherPostRequest.Line debit = new VoucherPostRequest.Line();
        debit.setSummary("明细账测试 借 " + debitCode);
        debit.setSubjectCode(debitCode);
        debit.setDebitAmount(value);

        VoucherPostRequest.Line credit = new VoucherPostRequest.Line();
        credit.setSummary("明细账测试 贷 " + creditCode);
        credit.setSubjectCode(creditCode);
        credit.setCreditAmount(value);

        req.setLines(List.of(debit, credit));
        return financeService.post(req);
    }

    /** 直接插一条分录：用于「科目不在 fin_account 里」的历史数据场景（post 会拒掉这种科目） */
    private void rawLine(LocalDate date, String subjectCode, String subjectName, String amount) {
        BigDecimal value = new BigDecimal(amount).setScale(4, java.math.RoundingMode.HALF_UP);
        FinVoucher voucher = new FinVoucher();
        voucher.setVoucherDate(date);
        voucher.setBizType("MANUAL_ADJUST");
        voucher.setBizId(bizSeq.incrementAndGet());
        voucher.setBizNo("RAW-" + voucher.getBizId());
        voucher.setTotalDebit(value);
        voucher.setTotalCredit(value);
        voucher.setStatus("POSTED");
        voucher.setDocNo("PZ-RAW-" + voucher.getBizId());
        voucherMapper.insert(voucher);

        FinVoucherLine line = new FinVoucherLine();
        line.setVoucherId(voucher.getId());
        line.setLineNo(1);
        line.setSummary("未映射科目测试");
        line.setSubjectCode(subjectCode);
        line.setSubjectName(subjectName);
        line.setDebitAmount(value);
        line.setCreditAmount(BigDecimal.ZERO);
        voucherLineMapper.insert(line);
    }

    /** 造一个 1002 的子科目（@AfterEach 会删） */
    private void childAccount() {
        FinAccount account = new FinAccount();
        account.setId(CHILD_ACCOUNT_ID);
        account.setCode(CHILD_CODE);
        account.setName("银行存款-测试子户");
        account.setCategory("ASSET");
        account.setStatus("ENABLED");
        account.setDeleted(false);
        accountMapper.insert(account);
    }

    /** 余额表某科目的 balance（已是「按方向的正数」，与明细账同口径，T3 直接比较） */
    private BigDecimal alignedBalance(String code, LocalDate from, LocalDate to) {
        SubjectBalanceRow row = financeService.subjectBalance(from, to).stream()
                .filter(r -> code.equals(r.getSubjectCode()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("余额表里没有科目 " + code));
        return row.getBalance();
    }

    private GeneralLedgerMonthView month(GeneralLedgerView view, String month) {
        return view.getMonths().stream()
                .filter(m -> month.equals(m.getMonth()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("总账里缺月份 " + month));
    }

    private void assertAmount(String expected, BigDecimal actual) {
        assertAmount(expected, actual, "金额不符");
    }

    /** 金额断言：用 compareTo 规避 4 位小数尾零写法差异 */
    private void assertAmount(String expected, BigDecimal actual, String message) {
        assertAmount(new BigDecimal(expected), actual, message);
    }

    private void assertAmount(BigDecimal expected, BigDecimal actual, String message) {
        assertNotNull(actual, message + "（实际为 null）");
        assertEquals(0, expected.compareTo(actual), message + "：期望 " + expected.toPlainString()
                + " 实际 " + actual.toPlainString());
    }
}
