package com.yichen;

import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.BankOpenItemView;
import com.yichen.finance.dto.BankReconBoardSummaryView;
import com.yichen.finance.dto.BankReconMatrixView;
import com.yichen.finance.dto.BankReconOpenItemsView;
import com.yichen.finance.dto.BankReconciliationView;
import com.yichen.finance.dto.BankStatementLineRequest;
import com.yichen.finance.dto.BankStatementSaveRequest;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinBankStatement;
import com.yichen.finance.service.BankReconBoardService;
import com.yichen.finance.service.BankReconciliationService;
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
 * M82 银行对账看板（设计见 docs/bank-recon-board-design.md）。
 *
 * <p>21 例覆盖五块：矩阵状态（T1~T8）、与 M81 的交叉护栏（T9）、账龄与归因（T10~T17）、
 * 首次出现期间（T18）、指标卡口径（T19~T20）。</p>
 *
 * <p><b>为什么期间与日期全部动态</b>：矩阵的末列是「当月」，写死 2026-12 的测试会在下个月变成
 * 「历史月」而把 {@code CURRENT} 判成 {@code MISSING}。测试里用 {@code YearMonth.now()} 造数，
 * 并保证所有凭证期间都没有 {@code fin_period} 行（无行 = 未关账，可直接记账）。</p>
 *
 * <p><b>锚点单</b>：t0 取「最早已确认期间的首日」，所以凡是需要长账龄（91 天）的用例都要先在
 * 3 个月前放一张已确认对账单。它对流水的要求是「至少一行」（M81 空单不能确认），
 * 因此锚点单带一对 ±10 的收支（自平），断言时按金额过滤掉它。</p>
 */
class BankReconBoardTest extends PostgresIntegrationTest {

    private static final String ACCOUNT = "1002";
    private static final YearMonth CURRENT = YearMonth.now();
    private static final String PERIOD = CURRENT.toString();
    private static final String PREV_PERIOD = CURRENT.minusMonths(1).toString();
    private static final String ANCHOR_PERIOD = CURRENT.minusMonths(3).toString();
    private static final LocalDate T1 = CURRENT.atEndOfMonth();
    private static final LocalDate IN_PERIOD = CURRENT.atDay(5);
    private static final AtomicLong BIZ_ID = new AtomicLong(990000L);

    /** 锚点单的成对流水金额：测试断言按金额过滤，避开它 */
    private static final BigDecimal ANCHOR_AMOUNT = new BigDecimal("10");

    @Autowired private BankReconBoardService board;
    @Autowired private BankReconciliationService reconciliationService;
    @Autowired private FinanceService financeService;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
    }

    // ------------------------------------------------------------ T1~T8 矩阵

    @Test
    @DisplayName("T1 矩阵：期间列数 = months，升序，末列 = 当月")
    void matrixPeriods() {
        BankReconMatrixView view = board.matrix(null, 5);

        assertEquals(5, view.getPeriods().size());
        assertEquals(CURRENT.minusMonths(4).toString(), view.getPeriods().get(0));
        assertEquals(PERIOD, view.getPeriods().get(4));
        assertFalse(Boolean.TRUE.equals(view.getTruncated()));
        assertFalse(view.getRows().isEmpty(), "测试库至少有一个 1002 银行科目");
    }

    @Test
    @DisplayName("T2 无对账单：已结束的月 = MISSING，当月 = CURRENT")
    void missingAndCurrent() {
        BankReconMatrixView.MatrixCell prev = cell(board.matrix(ACCOUNT, 2), PREV_PERIOD);
        BankReconMatrixView.MatrixCell current = cell(board.matrix(ACCOUNT, 2), PERIOD);

        assertEquals(BankReconMatrixView.MISSING, prev.getStatus(), "上月已结束且没单 = 逾期");
        assertEquals(BankReconMatrixView.CURRENT, current.getStatus(), "当月未结束 = 还没到");
        assertNull(current.getStatementNo());
    }

    @Test
    @DisplayName("T3 草稿：状态 DRAFT，不被当成 MISSING，也不影响自平字段")
    void draftCell() {
        createDraft(PERIOD, "500", "600", line(IN_PERIOD, "100", null));

        BankReconMatrixView.MatrixCell cell = cell(board.matrix(ACCOUNT, 2), PERIOD);

        assertEquals(BankReconMatrixView.DRAFT, cell.getStatus());
        assertNotNull(cell.getStatementNo());
        assertEquals(1, cell.getLineCount());
        assertEquals(0, new BigDecimal("500").compareTo(cell.getBegin()));
    }

    @Test
    @DisplayName("T4 已确认且自平：OK，selfDiff = 0")
    void confirmedAndBalanced() {
        confirmStatement(PERIOD, "500", "600", line(IN_PERIOD, "100", null));

        BankReconMatrixView.MatrixCell cell = cell(board.matrix(ACCOUNT, 2), PERIOD);

        assertEquals(BankReconMatrixView.OK, cell.getStatus());
        assertEquals(0, BigDecimal.ZERO.compareTo(cell.getSelfDiff()));
        assertEquals(0, new BigDecimal("600").compareTo(cell.getEnd()));
    }

    @Test
    @DisplayName("T5 已确认但期初+收−支≠期末：MISMATCH，selfDiff 有符号")
    void confirmedButNotSelfBalanced() {
        confirmStatement(PERIOD, "500", "560", line(IN_PERIOD, "100", null));

        BankReconMatrixView.MatrixCell cell = cell(board.matrix(ACCOUNT, 2), PERIOD);

        assertEquals(BankReconMatrixView.MISMATCH, cell.getStatus());
        // selfDiff = (500 + 100) − 560 = +40：期末比「期初+收」少 40，差异为正
        assertEquals(0, new BigDecimal("40").compareTo(cell.getSelfDiff()));
    }

    @Test
    @DisplayName("T6 账户筛选：只回该账户；不筛选时包含该账户")
    void accountFilter() {
        BankReconMatrixView filtered = board.matrix(ACCOUNT, 3);
        assertEquals(1, filtered.getRows().size());
        assertEquals(ACCOUNT, filtered.getRows().get(0).getAccountCode());

        BankReconMatrixView all = board.matrix(null, 3);
        assertTrue(all.getRows().stream().anyMatch(r -> ACCOUNT.equals(r.getAccountCode())));
    }

    @Test
    @DisplayName("T7 months 越界：0 与 25 都是 10001，1 与 24 可用")
    void monthsRange() {
        BusinessException zero = assertThrows(BusinessException.class, () -> board.matrix(null, 0));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), zero.getCode());
        assertTrue(zero.getMessage().contains("1~24"), zero.getMessage());

        BusinessException tooMany = assertThrows(BusinessException.class, () -> board.matrix(null, 25));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), tooMany.getCode());

        assertEquals(1, board.matrix(null, 1).getPeriods().size());
        assertEquals(24, board.matrix(null, 24).getPeriods().size());
    }

    @Test
    @DisplayName("T8 非银行存款科目（1001）：10001")
    void nonBankAccountRejected() {
        BusinessException ex = assertThrows(BusinessException.class, () -> board.matrix("1001", 3));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("1002"), ex.getMessage());
    }

    // ------------------------------------------------------------ T9 交叉护栏

    @Test
    @DisplayName("T9 交叉护栏：open-items 四类金额 == M81 调节表四类金额（同一账户同一期间）")
    void totalsMatchReconciliation() {
        FinBankStatement statement = confirmStatement(PERIOD, "1000", "1000",
                line(IN_PERIOD, "100", null), line(IN_PERIOD, null, "40"));
        // 企业侧未达：两条收入 + 一条支出（都落在 t0..t1 且未被匹配）
        postCash(IN_PERIOD, "已记未到账 1", "100", true);
        postCash(IN_PERIOD, "已记未到账 2", "40", false);
        postCash(IN_PERIOD, "已记未到账 3", "7.50", true);

        BankReconOpenItemsView items = board.openItems(ACCOUNT, PERIOD);
        BankReconciliationView recon = reconciliationService.reconciliation(ACCOUNT, null, statement.getId());

        assertEquals(0, recon.getBookReceiptNotBank().compareTo(items.getTotals().getBookReceiptNotBank()),
                "企业已收银行未收必须与调节表一致");
        assertEquals(0, recon.getBookPaymentNotBank().compareTo(items.getTotals().getBookPaymentNotBank()));
        assertEquals(0, recon.getBankReceiptNotBook().compareTo(items.getTotals().getBankReceiptNotBook()));
        assertEquals(0, recon.getBankPaymentNotBook().compareTo(items.getTotals().getBankPaymentNotBook()));
        // BigDecimal 比较一律 compareTo：equals 对 scale 敏感，107.5000 与 107.5 不相等
        assertEquals(0, new BigDecimal("107.50").compareTo(items.getTotals().getBookReceiptNotBank()));
        assertEquals(0, new BigDecimal("40").compareTo(items.getTotals().getBookPaymentNotBank()));
        assertEquals(PERIOD, items.getPeriod());
        assertEquals(T1, items.getAsOf(), "账龄基准 = 该期间末日");
    }

    // ------------------------------------------------------------ T10~T17 账龄与归因

    @Test
    @DisplayName("T10 账龄与分档：0 / 30 落 0-30，31 落 31-60，91 落 90+")
    void agingBuckets() {
        confirmStatement(ANCHOR_PERIOD, "0", "0",
                line(LocalDate.parse(ANCHOR_PERIOD + "-05"), "10", null),
                line(LocalDate.parse(ANCHOR_PERIOD + "-05"), null, "10"));
        confirmStatement(PERIOD, "0", "1", line(IN_PERIOD, "1", null));
        postCash(T1, "当天", "100", true);
        postCash(T1.minusDays(30), "30 天", "101", true);
        postCash(T1.minusDays(31), "31 天", "102", true);
        postCash(T1.minusDays(91), "91 天", "103", true);

        BankReconOpenItemsView view = board.openItems(ACCOUNT, PERIOD);

        assertEquals(0, item(view, "100").getAgeDays());
        assertEquals("0-30", item(view, "100").getBucket());
        assertEquals(30, item(view, "101").getAgeDays());
        assertEquals("0-30", item(view, "101").getBucket());
        assertEquals(31, item(view, "102").getAgeDays());
        assertEquals("31-60", item(view, "102").getBucket());
        assertEquals(91, item(view, "103").getAgeDays());
        assertEquals("90+", item(view, "103").getBucket());
    }

    @Test
    @DisplayName("T11 可勾对：两侧同额同向 → 都带 PAIRABLE 且 pairWith 互指")
    void pairableBothSides() {
        FinBankStatement statement = confirmStatement(PERIOD, "0", "0", line(IN_PERIOD, "100", null));
        postCash(IN_PERIOD, "企业已记", "100", true);

        BankReconOpenItemsView view = board.openItems(ACCOUNT, PERIOD);
        BankOpenItemView book = item(view, "100");
        BankOpenItemView bank = bankItem(view, "100");

        assertTrue(book.getFlags().contains(BankOpenItemView.FLAG_PAIRABLE));
        assertTrue(bank.getFlags().contains(BankOpenItemView.FLAG_PAIRABLE));
        assertEquals(BankOpenItemView.SIDE_BANK + ":" + statement.getDocNo() + "#1", book.getPairWith());
        assertTrue(bank.getPairWith().startsWith(BankOpenItemView.SIDE_BOOK + ":"), bank.getPairWith());
    }

    @Test
    @DisplayName("T12 方向相反不算可配对（企业已收 vs 银行已付）")
    void oppositeDirectionNotPairable() {
        confirmStatement(PERIOD, "0", "0", line(IN_PERIOD, null, "100"));
        postCash(IN_PERIOD, "企业已收", "100", true);

        BankReconOpenItemsView view = board.openItems(ACCOUNT, PERIOD);

        assertFalse(item(view, "100").getFlags().contains(BankOpenItemView.FLAG_PAIRABLE));
        assertFalse(bankItem(view, "100").getFlags().contains(BankOpenItemView.FLAG_PAIRABLE));
    }

    @Test
    @DisplayName("T12b 同额多对多：只有日期最接近的一条带 pairWith，另一条仍有 PAIRABLE")
    void manyToManyPairsByNearestDate() {
        FinBankStatement statement = confirmStatement(PERIOD, "0", "0", line(IN_PERIOD, "100", null));
        postCash(IN_PERIOD, "近的", "100", true);
        postCash(T1.minusDays(20), "远的", "100", true);

        BankReconOpenItemsView view = board.openItems(ACCOUNT, PERIOD);
        List<BankOpenItemView> books = view.getBookItems().stream()
                .filter(i -> "IN".equals(i.getDirection()))
                .filter(i -> i.getAmount().compareTo(new BigDecimal("100")) == 0)
                .toList();

        assertEquals(2, books.size());
        long paired = books.stream().filter(i -> i.getPairWith() != null).count();
        assertEquals(1, paired, "一对一贪心只配一条");
        assertEquals(BankOpenItemView.SIDE_BANK + ":" + statement.getDocNo() + "#1",
                books.stream().filter(i -> i.getPairWith() != null).findFirst().orElseThrow().getPairWith());
        assertTrue(books.stream().allMatch(i -> i.getFlags().contains(BankOpenItemView.FLAG_PAIRABLE)));
    }

    @Test
    @DisplayName("T13 金额差 0.02 不算同额（界面两位小数口径）")
    void amountTolerance() {
        confirmStatement(PERIOD, "0", "0", line(IN_PERIOD, "100.02", null));
        postCash(IN_PERIOD, "企业已记 100", "100", true);

        BankReconOpenItemsView view = board.openItems(ACCOUNT, PERIOD);

        assertFalse(item(view, "100").getFlags().contains(BankOpenItemView.FLAG_PAIRABLE));
        assertFalse(bankItem(view, "100.02").getFlags().contains(BankOpenItemView.FLAG_PAIRABLE));
    }

    @Test
    @DisplayName("T14 疑似重复：同侧同额两条 → 都标并带同组单号")
    void suspectDuplicate() {
        confirmStatement(PERIOD, "0", "1", line(IN_PERIOD, "1", null));
        postCash(IN_PERIOD, "重复候选 1", "100", true);
        postCash(IN_PERIOD.minusDays(1), "重复候选 2", "100", true);

        BankReconOpenItemsView view = board.openItems(ACCOUNT, PERIOD);
        List<BankOpenItemView> books = view.getBookItems().stream()
                .filter(i -> i.getAmount().compareTo(new BigDecimal("100")) == 0)
                .toList();

        assertEquals(2, books.size());
        assertTrue(books.stream().allMatch(i -> i.getFlags().contains(BankOpenItemView.FLAG_SUSPECT_DUPLICATE)));
        assertTrue(books.stream().allMatch(i -> i.getDuplicateGroup() != null && i.getDuplicateGroup().size() == 2));
    }

    @Test
    @DisplayName("T15 长期挂账：91 天标 AGED，90 天不标")
    void agedFlag() {
        confirmStatement(ANCHOR_PERIOD, "0", "0",
                line(LocalDate.parse(ANCHOR_PERIOD + "-05"), "10", null),
                line(LocalDate.parse(ANCHOR_PERIOD + "-05"), null, "10"));
        confirmStatement(PERIOD, "0", "1", line(IN_PERIOD, "1", null));
        postCash(T1.minusDays(91), "91 天", "103", true);
        postCash(T1.minusDays(90), "90 天", "104", true);

        BankReconOpenItemsView view = board.openItems(ACCOUNT, PERIOD);

        assertTrue(item(view, "103").getFlags().contains(BankOpenItemView.FLAG_AGED));
        assertFalse(item(view, "104").getFlags().contains(BankOpenItemView.FLAG_AGED));
    }

    @Test
    @DisplayName("T16 一条可同时带 PAIRABLE + AGED")
    void multipleFlags() {
        confirmStatement(ANCHOR_PERIOD, "0", "0",
                line(LocalDate.parse(ANCHOR_PERIOD + "-05"), "10", null),
                line(LocalDate.parse(ANCHOR_PERIOD + "-05"), null, "10"));
        // 银行侧流水日期受「必须在本期间内」约束，长账龄只能靠企业侧凭证；配对只看金额+方向
        confirmStatement(PERIOD, "0", "200", line(IN_PERIOD, "200", null));
        postCash(T1.minusDays(97), "老账", "200", true);

        BankReconOpenItemsView view = board.openItems(ACCOUNT, PERIOD);
        BankOpenItemView book = item(view, "200");

        assertTrue(book.getFlags().contains(BankOpenItemView.FLAG_AGED));
        assertTrue(book.getFlags().contains(BankOpenItemView.FLAG_PAIRABLE));
        assertNotNull(book.getPairWith());
    }

    @Test
    @DisplayName("T17 已忽略的流水不进未达明细（M81 D8 的延续）")
    void ignoredLineExcluded() {
        FinBankStatement statement = confirmStatement(PERIOD, "0", "0",
                line(IN_PERIOD, "100", null), line(IN_PERIOD, "50", null));
        Long lineId = jdbc.queryForObject(
                "SELECT id FROM fin_bank_statement_line WHERE statement_id = ? AND seq = 2",
                Long.class, statement.getId());
        reconciliationService.reopen(statement.getId(), "测试忽略");
        var ignore = new com.yichen.finance.dto.BankIgnoreRequest();
        ignore.setReason("银行结息，企业不记账");
        reconciliationService.ignore(statement.getId(), lineId, ignore);
        reconciliationService.confirm(statement.getId());

        BankReconOpenItemsView view = board.openItems(ACCOUNT, PERIOD);

        assertEquals(1, view.getBankItems().size(), "只剩未忽略的那条");
        assertEquals(0, new BigDecimal("100").compareTo(view.getBankItems().get(0).getAmount()));
    }

    // ------------------------------------------------------------ T18 首次出现期间

    @Test
    @DisplayName("T18 首次出现期间：上月就未达、本月仍未达 → firstSeen = 上月，挂 2 期")
    void firstSeenPeriod() {
        LocalDate prevDate = LocalDate.parse(PREV_PERIOD + "-10");
        confirmStatement(PREV_PERIOD, "0", "1", line(prevDate, "1", null));
        postCash(prevDate, "上月就挂着的", "300", true);
        confirmStatement(PERIOD, "0", "1", line(IN_PERIOD, "1", null));

        BankReconOpenItemsView view = board.openItems(ACCOUNT, PERIOD);
        BankOpenItemView item = item(view, "300");

        assertEquals(PREV_PERIOD, item.getFirstSeenPeriod());
        assertEquals(2, item.getPeriodsOutstanding());
    }

    // ------------------------------------------------------------ T19~T20 指标卡

    @Test
    @DisplayName("T19 指标卡跟账户筛选走：筛选只统计该账户")
    void summaryFollowsFilter() {
        confirmStatement(PERIOD, "0", "1", line(IN_PERIOD, "1", null));
        postCash(IN_PERIOD, "未达 100", "100", true);

        BankReconBoardSummaryView filtered = board.summary(ACCOUNT, 6);
        assertEquals(List.of(ACCOUNT), filtered.getAccounts());
        assertEquals(1, filtered.getTotalAccounts());
        assertEquals(1, filtered.getConfirmedCurrent(), "当月已确认账户数");
        assertEquals(2, filtered.getOpenItemCount(), "企业侧 1 条 + 对账单那 1 元未匹配流水 1 条");
        assertEquals(0, new BigDecimal("100").compareTo(filtered.getBookOpenAmount()));
        assertEquals(0, new BigDecimal("1").compareTo(filtered.getBankOpenAmount()));
        assertNotNull(filtered.getOldest());
        assertEquals(BankOpenItemView.SIDE_BOOK, filtered.getOldest().getSide());

        BankReconBoardSummaryView all = board.summary(null, 6);
        assertTrue(all.getAccounts().contains(ACCOUNT));
        assertTrue(all.getOpenItemCount() >= filtered.getOpenItemCount());
    }

    @Test
    @DisplayName("T20 无已确认对账单：matrix 正常返回，open-items 报 10001 并点名期间")
    void noConfirmedStatement() {
        BankReconMatrixView view = board.matrix(ACCOUNT, 2);
        assertEquals(1, view.getRows().size());
        assertEquals(BankReconMatrixView.CURRENT, cell(view, PERIOD).getStatus());

        createDraft(PERIOD, "0", "0", line(IN_PERIOD, "1", null));
        BusinessException ex = assertThrows(BusinessException.class,
                () -> board.openItems(ACCOUNT, PERIOD));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("已确认"), ex.getMessage());

        BusinessException badPeriod = assertThrows(BusinessException.class,
                () -> board.openItems(ACCOUNT, "2026-13"));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), badPeriod.getCode());
    }

    // ------------------------------------------------------------ 造数与断言辅助

    private BankReconMatrixView.MatrixCell cell(BankReconMatrixView view, String period) {
        return view.getRows().stream()
                .filter(row -> ACCOUNT.equals(row.getAccountCode()))
                .flatMap(row -> row.getCells().stream())
                .filter(cell -> period.equals(cell.getPeriod()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("矩阵里没有期间 " + period));
    }

    /** 企业侧未达：按金额找（金额唯一是各用例自己保证的） */
    private BankOpenItemView item(BankReconOpenItemsView view, String amount) {
        BigDecimal target = new BigDecimal(amount);
        return view.getBookItems().stream()
                .filter(i -> i.getAmount().compareTo(target) == 0)
                .findFirst()
                .orElseThrow(() -> new AssertionError("企业侧没有金额 " + amount + " 的未达项"));
    }

    private BankOpenItemView bankItem(BankReconOpenItemsView view, String amount) {
        BigDecimal target = new BigDecimal(amount);
        return view.getBankItems().stream()
                .filter(i -> i.getAmount().compareTo(target) == 0)
                .findFirst()
                .orElseThrow(() -> new AssertionError("银行侧没有金额 " + amount + " 的未达项"));
    }

    private FinBankStatement createDraft(String period, String begin, String end,
                                         BankStatementLineRequest... lines) {
        BankStatementSaveRequest req = new BankStatementSaveRequest();
        req.setAccountCode(ACCOUNT);
        req.setPeriod(period);
        req.setBeginBalance(new BigDecimal(begin));
        req.setEndBalance(new BigDecimal(end));
        req.setLines(List.of(lines));
        return reconciliationService.create(req).getStatement();
    }

    private FinBankStatement confirmStatement(String period, String begin, String end,
                                              BankStatementLineRequest... lines) {
        FinBankStatement draft = createDraft(period, begin, end, lines);
        return reconciliationService.confirm(draft.getId());
    }

    private BankStatementLineRequest line(LocalDate date, String in, String out) {
        BankStatementLineRequest req = new BankStatementLineRequest();
        req.setTradeDate(date);
        req.setSummary("银行流水 " + date);
        req.setCounterparty("测试对方");
        req.setRefNo("REF-" + BIZ_ID.incrementAndGet());
        req.setInAmount(in == null ? null : new BigDecimal(in));
        req.setOutAmount(out == null ? null : new BigDecimal(out));
        return req;
    }

    /** 造一张现金流凭证：income=true 借 1002 / 贷 1122，false 借 1122 / 贷 1002 */
    private void postCash(LocalDate date, String summary, String amount, boolean income) {
        BigDecimal value = new BigDecimal(amount);
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType("MANUAL");
        req.setBizId(BIZ_ID.incrementAndGet());
        req.setBizNo("T-" + req.getBizId());
        req.setVoucherDate(date);
        req.setRemark(summary);
        VoucherPostRequest.Line cash = new VoucherPostRequest.Line();
        cash.setSummary(summary);
        cash.setSubjectCode(ACCOUNT);
        VoucherPostRequest.Line counter = new VoucherPostRequest.Line();
        counter.setSummary(summary);
        counter.setSubjectCode("1122");
        if (income) {
            cash.setDebitAmount(value);
            counter.setCreditAmount(value);
        } else {
            cash.setCreditAmount(value);
            counter.setDebitAmount(value);
        }
        req.setLines(List.of(cash, counter));
        financeService.post(req);
    }
}
