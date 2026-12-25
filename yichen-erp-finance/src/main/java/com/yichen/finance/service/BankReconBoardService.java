package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.BankOpenItemView;
import com.yichen.finance.dto.BankReconBoardSummaryView;
import com.yichen.finance.dto.BankReconMatrixView;
import com.yichen.finance.dto.BankReconOpenItemsView;
import com.yichen.finance.dto.BankVoucherLineView;
import com.yichen.finance.entity.FinAccount;
import com.yichen.finance.entity.FinBankStatement;
import com.yichen.finance.entity.FinBankStatementLine;
import com.yichen.finance.mapper.FinBankStatementLineMapper;
import com.yichen.finance.mapper.FinBankStatementMapper;
import com.yichen.finance.support.AgeBucket;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.HashSet;

/**
 * 银行对账看板（M82）：月结矩阵 + 未达账项归因 + 账龄追踪，全部只读、零新增表。
 *
 * <p>口径见 {@code docs/bank-recon-board-design.md}，四条最容易写错的：</p>
 * <ul>
 *   <li><b>账龄基准是「该快照期间的期末日」不是今天</b>（D2）：用今天会让同一个月份的数字每天漂移。</li>
 *   <li><b>「自平」≠「相符」</b>（D6）：矩阵只判 {@code 期末 = 期初 + 收 − 支}，
 *       真正的相符要算四类未达（M81 调节表的 {@code diff}）。</li>
 *   <li><b>四类未达金额必须由 M81 同一批 SQL 算</b>（D11/D13）：重写一份一定会漂移。</li>
 *   <li><b>合计跟账户筛选走</b>（D8）：刻意与存货估值表的「汇总一律全量」相反（坑 41/64）。</li>
 * </ul>
 *
 * <p>未达两侧的 SQL 在 {@link FinBankStatementLineMapper}（M81 写的），本类<b>只消费不修改</b>；
 * 「一个分录只能被一条流水匹配」这条约束在库上（{@code uk_fin_bank_line_voucher}），本类不做任何写。</p>
 */
@Service
@RequiredArgsConstructor
public class BankReconBoardService {

    private static final int MIN_MONTHS = 1;
    private static final int MAX_MONTHS = 24;
    /** 账户数上限：超出只截断，不报错（看板必须能打开） */
    private static final int MAX_ACCOUNTS = 50;
    /** 单次未达返回上限（两侧合计），超出置 truncated */
    private static final int MAX_OPEN_ITEMS = 2000;

    private static final DateTimeFormatter PERIOD_FMT = DateTimeFormatter.ofPattern("yyyy-MM");

    private final FinBankStatementMapper statementMapper;
    private final FinBankStatementLineMapper lineMapper;
    private final BankReconciliationService reconciliationService;

    // ------------------------------------------------------------------ 矩阵

    /** 月结矩阵：账户 × 最近 N 月，末列固定当月（D7：格内不出未达数） */
    public BankReconMatrixView matrix(String accountCode, Integer months) {
        int n = normalizeMonths(months);
        AccountScope scope = resolveAccounts(accountCode);
        List<String> periods = recentPeriods(n);
        List<BankReconMatrixView.MatrixRow> rows = buildRows(scope.accounts, periods);

        BankReconMatrixView view = new BankReconMatrixView();
        view.setPeriods(periods);
        view.setRows(rows);
        view.setTruncated(scope.truncated);
        view.setGeneratedAt(LocalDateTime.now());
        return view;
    }

    // ------------------------------------------------------------------ 指标卡

    /**
     * 指标卡（D8：跟账户筛选走）。
     *
     * <p>未达部分对每个账户取「它自己最新已确认期间」的快照，各账户基准日可能不同——
     * 这是正确行为（账龄回答「相对它那份对账单挂了多久」），前端副标题要写明。</p>
     */
    public BankReconBoardSummaryView summary(String accountCode, Integer months) {
        int n = normalizeMonths(months);
        AccountScope scope = resolveAccounts(accountCode);
        List<String> periods = recentPeriods(n);
        List<BankReconMatrixView.MatrixRow> rows = buildRows(scope.accounts, periods);
        String currentPeriod = YearMonth.now().format(PERIOD_FMT);

        int confirmedCurrent = 0;
        int overdueCells = 0;
        int mismatchCells = 0;
        for (BankReconMatrixView.MatrixRow row : rows) {
            for (BankReconMatrixView.MatrixCell cell : row.getCells()) {
                if (currentPeriod.equals(cell.getPeriod())
                        && BankReconMatrixView.OK.equals(cell.getStatus())) {
                    confirmedCurrent++;
                }
                if (BankReconMatrixView.MISSING.equals(cell.getStatus())) {
                    overdueCells++;
                }
                if (BankReconMatrixView.MISMATCH.equals(cell.getStatus())) {
                    mismatchCells++;
                }
            }
        }

        int openCount = 0;
        BigDecimal bookAmount = BigDecimal.ZERO;
        BigDecimal bankAmount = BigDecimal.ZERO;
        BankReconBoardSummaryView.Oldest oldest = null;
        for (FinAccount account : scope.accounts) {
            List<FinBankStatement> confirmed = confirmedStatements(account.getCode());
            if (confirmed.isEmpty()) {
                continue;
            }
            LocalDate t0 = confirmed.get(0).periodFrom();
            LocalDate t1 = confirmed.get(confirmed.size() - 1).periodTo();
            List<BankVoucherLineView> book = lineMapper.selectBookUnmatched(account.getCode(), t0, t1);
            List<FinBankStatementLine> bank = lineMapper.selectBankUnmatched(account.getCode(), t0, t1);
            openCount += book.size() + bank.size();

            for (BankVoucherLineView row : book) {
                bookAmount = bookAmount.add(nvl(row.getDebitAmount())).add(nvl(row.getCreditAmount()));
                int age = ageDays(row.getVoucherDate(), t1);
                if (oldest == null || age > oldest.getAgeDays()) {
                    oldest = oldestOf(BankOpenItemView.SIDE_BOOK, row.getVoucherNo(), age,
                            nvl(row.getDebitAmount()).add(nvl(row.getCreditAmount())));
                }
            }
            for (FinBankStatementLine row : bank) {
                bankAmount = bankAmount.add(nvl(row.getInAmount())).add(nvl(row.getOutAmount()));
                int age = ageDays(row.getTradeDate(), t1);
                if (oldest == null || age > oldest.getAgeDays()) {
                    oldest = oldestOf(BankOpenItemView.SIDE_BANK, statementNoOf(row, confirmed), age,
                            nvl(row.getInAmount()).add(nvl(row.getOutAmount())));
                }
            }
        }

        BankReconBoardSummaryView view = new BankReconBoardSummaryView();
        view.setAccounts(scope.accounts.stream().map(FinAccount::getCode).toList());
        view.setCurrentPeriod(currentPeriod);
        view.setConfirmedCurrent(confirmedCurrent);
        view.setTotalAccounts(scope.accounts.size());
        view.setOverdueCells(overdueCells);
        view.setMismatchCells(mismatchCells);
        view.setOpenItemCount(openCount);
        view.setBookOpenAmount(scaled(bookAmount));
        view.setBankOpenAmount(scaled(bankAmount));
        view.setOldest(oldest);
        view.setTruncated(scope.truncated);
        return view;
    }

    // ------------------------------------------------------------------ 未达明细

    /**
     * 某账户某个已确认期间的未达明细 + 三条归因标记 + 首次出现期间。
     *
     * @param period 缺省 = 该账户最新一张已确认对账单的期间
     */
    public BankReconOpenItemsView openItems(String accountCode, String period) {
        FinAccount account = reconciliationService.requireAccount(accountCode.trim());
        List<FinBankStatement> confirmed = confirmedStatements(account.getCode());
        if (confirmed.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "科目 " + account.getCode() + " 还没有已确认的银行对账单");
        }
        FinBankStatement target = resolveTarget(confirmed, period);
        LocalDate t0 = confirmed.get(0).periodFrom();
        LocalDate t1 = target.periodTo();

        Map<Long, String> statementNos = new HashMap<>();
        for (FinBankStatement statement : confirmed) {
            statementNos.put(statement.getId(), statement.getDocNo());
        }

        List<BankOpenItemView> bookItems = toBookItems(
                lineMapper.selectBookUnmatched(account.getCode(), t0, t1), t1);
        List<BankOpenItemView> bankItems = toBankItems(
                lineMapper.selectBankUnmatched(account.getCode(), t0, t1), t1, statementNos);

        markDuplicates(bookItems);
        markDuplicates(bankItems);
        markPairs(bookItems, bankItems);
        fillFirstSeen(confirmed, target, account.getCode(), t0, bookItems, bankItems);

        sortItems(bookItems);
        sortItems(bankItems);

        BankReconOpenItemsView.Totals totals = new BankReconOpenItemsView.Totals();
        BigDecimal bookReceipt = BigDecimal.ZERO;
        BigDecimal bookPayment = BigDecimal.ZERO;
        for (BankOpenItemView item : bookItems) {
            if ("IN".equals(item.getDirection())) {
                bookReceipt = bookReceipt.add(item.getAmount());
            } else {
                bookPayment = bookPayment.add(item.getAmount());
            }
        }
        BigDecimal bankReceipt = BigDecimal.ZERO;
        BigDecimal bankPayment = BigDecimal.ZERO;
        for (BankOpenItemView item : bankItems) {
            if ("IN".equals(item.getDirection())) {
                bankReceipt = bankReceipt.add(item.getAmount());
            } else {
                bankPayment = bankPayment.add(item.getAmount());
            }
        }
        totals.setBookReceiptNotBank(scaled(bookReceipt));
        totals.setBookPaymentNotBank(scaled(bookPayment));
        totals.setBankReceiptNotBook(scaled(bankReceipt));
        totals.setBankPaymentNotBook(scaled(bankPayment));

        boolean truncated = bookItems.size() + bankItems.size() > MAX_OPEN_ITEMS;
        if (truncated) {
            // 两侧都按「最老在前」排好了，超限先砍银行侧尾部，再砍企业侧尾部
            int room = MAX_OPEN_ITEMS - bankItems.size();
            if (room < 0) {
                bankItems = new ArrayList<>(bankItems.subList(0, MAX_OPEN_ITEMS));
                bookItems = new ArrayList<>();
            } else if (bookItems.size() > room) {
                bookItems = new ArrayList<>(bookItems.subList(0, room));
            }
        }

        BankReconOpenItemsView view = new BankReconOpenItemsView();
        view.setAccountCode(account.getCode());
        view.setAccountName(account.getName());
        view.setPeriod(target.getPeriod());
        view.setAsOf(t1);
        view.setPeriodFrom(t0);
        view.setTotals(totals);
        view.setBookItems(bookItems);
        view.setBankItems(bankItems);
        view.setTruncated(truncated);
        return view;
    }

    // ------------------------------------------------------------------ 内部：账户与期间

    private record AccountScope(List<FinAccount> accounts, boolean truncated) {
    }

    private AccountScope resolveAccounts(String accountCode) {
        if (accountCode != null && !accountCode.isBlank()) {
            return new AccountScope(
                    List.of(reconciliationService.requireAccount(accountCode.trim())), false);
        }
        List<FinAccount> all = reconciliationService.accountOptions();
        if (all.size() > MAX_ACCOUNTS) {
            return new AccountScope(new ArrayList<>(all.subList(0, MAX_ACCOUNTS)), true);
        }
        return new AccountScope(all, false);
    }

    private int normalizeMonths(Integer months) {
        int value = months == null ? 12 : months;
        if (value < MIN_MONTHS || value > MAX_MONTHS) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "查询月数需在 1~24 之间");
        }
        return value;
    }

    /** 最近 n 个自然月，升序，末列 = 当月 */
    private List<String> recentPeriods(int months) {
        YearMonth current = YearMonth.now();
        List<String> periods = new ArrayList<>(months);
        for (int i = months - 1; i >= 0; i--) {
            periods.add(current.minusMonths(i).format(PERIOD_FMT));
        }
        return periods;
    }

    private Map<String, FinBankStatement> loadStatements(List<FinAccount> accounts,
                                                        List<String> periods) {
        Map<String, FinBankStatement> result = new HashMap<>();
        if (accounts.isEmpty() || periods.isEmpty()) {
            return result;
        }
        List<String> codes = accounts.stream().map(FinAccount::getCode).toList();
        List<FinBankStatement> statements = statementMapper.selectList(
                new LambdaQueryWrapper<FinBankStatement>()
                        .in(FinBankStatement::getAccountCode, codes)
                        .between(FinBankStatement::getPeriod, periods.get(0), periods.get(periods.size() - 1)));
        for (FinBankStatement statement : statements) {
            result.put(key(statement.getAccountCode(), statement.getPeriod()), statement);
        }
        return result;
    }

    private List<BankReconMatrixView.MatrixRow> buildRows(List<FinAccount> accounts,
                                                         List<String> periods) {
        Map<String, FinBankStatement> byKey = loadStatements(accounts, periods);
        LocalDate today = LocalDate.now();
        List<BankReconMatrixView.MatrixRow> rows = new ArrayList<>(accounts.size());
        for (FinAccount account : accounts) {
            BankReconMatrixView.MatrixRow row = new BankReconMatrixView.MatrixRow();
            row.setAccountCode(account.getCode());
            row.setAccountName(account.getName());
            List<BankReconMatrixView.MatrixCell> cells = new ArrayList<>(periods.size());
            for (String period : periods) {
                BankReconMatrixView.MatrixCell cell = new BankReconMatrixView.MatrixCell();
                cell.setPeriod(period);
                FinBankStatement statement = byKey.get(key(account.getCode(), period));
                if (statement == null) {
                    // 已结束的期间没对账单 = 逾期（红）；当月/未结束 = 还没到（灰）
                    cell.setStatus(monthEnd(period).isBefore(today)
                            ? BankReconMatrixView.MISSING
                            : BankReconMatrixView.CURRENT);
                } else {
                    cell.setStatementNo(statement.getDocNo());
                    cell.setLineCount(statement.getLineCount());
                    cell.setBegin(scaled(statement.getBeginBalance()));
                    cell.setEnd(scaled(statement.getEndBalance()));
                    cell.setInTotal(scaled(statement.getInTotal()));
                    cell.setOutTotal(scaled(statement.getOutTotal()));
                    cell.setSelfDiff(scaled(statement.selfDiff()));
                    if (statement.isDraft()) {
                        cell.setStatus(BankReconMatrixView.DRAFT);
                    } else {
                        cell.setStatus(statement.isSelfBalanced()
                                ? BankReconMatrixView.OK
                                : BankReconMatrixView.MISMATCH);
                    }
                }
                cells.add(cell);
            }
            row.setCells(cells);
            rows.add(row);
        }
        return rows;
    }

    /** 该账户全部已确认对账单，按期间升序（调节表的 t0/t1 与首次期间追踪都依赖这个顺序） */
    private List<FinBankStatement> confirmedStatements(String accountCode) {
        return statementMapper.selectList(new LambdaQueryWrapper<FinBankStatement>()
                .eq(FinBankStatement::getAccountCode, accountCode)
                .eq(FinBankStatement::getStatus, FinBankStatement.STATUS_CONFIRMED)
                .orderByAsc(FinBankStatement::getPeriod));
    }

    private FinBankStatement resolveTarget(List<FinBankStatement> confirmed, String period) {
        if (period == null || period.isBlank()) {
            return confirmed.get(confirmed.size() - 1);
        }
        String normalized = normalizePeriod(period);
        for (FinBankStatement statement : confirmed) {
            if (normalized.equals(statement.getPeriod())) {
                return statement;
            }
        }
        throw new BusinessException(ErrorCode.PARAM_ERROR,
                normalized + " 还没有已确认的银行对账单");
    }

    private String normalizePeriod(String period) {
        String raw = period.trim().replace("/", "-");
        if (raw.length() == 6 && raw.chars().allMatch(Character::isDigit)) {
            raw = raw.substring(0, 4) + "-" + raw.substring(4);
        }
        try {
            return YearMonth.parse(raw, PERIOD_FMT).format(PERIOD_FMT);
        } catch (DateTimeParseException ex) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "期间格式应为 yyyy-MM");
        }
    }

    // ------------------------------------------------------------------ 内部：未达项转换与归因

    private List<BankOpenItemView> toBookItems(List<BankVoucherLineView> rows, LocalDate asOf) {
        List<BankOpenItemView> items = new ArrayList<>(rows.size());
        for (BankVoucherLineView row : rows) {
            boolean inbound = nvl(row.getDebitAmount()).signum() > 0;
            BankOpenItemView item = baseItem(BankOpenItemView.SIDE_BOOK, row.getVoucherDate(), asOf);
            item.setDocNo(row.getVoucherNo());
            item.setLineRef(row.getLineNo());
            item.setSummary(row.getSummary());
            item.setDirection(inbound ? "IN" : "OUT");
            item.setAmount(scaled(inbound ? row.getDebitAmount() : row.getCreditAmount()));
            item.setLineId(row.getLineId());
            items.add(item);
        }
        return items;
    }

    private List<BankOpenItemView> toBankItems(List<FinBankStatementLine> rows, LocalDate asOf,
                                               Map<Long, String> statementNos) {
        List<BankOpenItemView> items = new ArrayList<>(rows.size());
        for (FinBankStatementLine row : rows) {
            boolean inbound = nvl(row.getInAmount()).signum() > 0;
            BankOpenItemView item = baseItem(BankOpenItemView.SIDE_BANK, row.getTradeDate(), asOf);
            item.setDocNo(statementNos.get(row.getStatementId()));
            item.setLineRef(row.getSeq());
            item.setSummary(row.getSummary());
            item.setCounterparty(row.getCounterparty());
            item.setDirection(inbound ? "IN" : "OUT");
            item.setAmount(scaled(inbound ? row.getInAmount() : row.getOutAmount()));
            item.setLineId(row.getId());
            items.add(item);
        }
        return items;
    }

    private BankOpenItemView baseItem(String side, LocalDate date, LocalDate asOf) {
        BankOpenItemView item = new BankOpenItemView();
        item.setSide(side);
        item.setDate(date);
        int age = ageDays(date, asOf);
        item.setAgeDays(age);
        item.setBucket(AgeBucket.bucketOf(age));
        item.setFlags(new ArrayList<>(2));
        if (AgeBucket.aged(age)) {
            item.getFlags().add(BankOpenItemView.FLAG_AGED);
        }
        return item;
    }

    /**
     * 疑似重复：同侧、同方向、同额（两位小数）出现 ≥ 2 条。
     * <p><b>不改任何数据、不自动合并</b>——重复与否只有人看得出来（D4）。</p>
     */
    private void markDuplicates(List<BankOpenItemView> items) {
        Map<String, List<BankOpenItemView>> groups = new LinkedHashMap<>();
        for (BankOpenItemView item : items) {
            groups.computeIfAbsent(sameValueKey(item), k -> new ArrayList<>()).add(item);
        }
        for (List<BankOpenItemView> group : groups.values()) {
            if (group.size() < 2) {
                continue;
            }
            List<String> refs = group.stream().map(this::refOf).toList();
            for (BankOpenItemView item : group) {
                item.getFlags().add(BankOpenItemView.FLAG_SUSPECT_DUPLICATE);
                item.setDuplicateGroup(refs);
            }
        }
    }

    /**
     * 可配对：相反侧存在同方向、同额（两位小数）的未达项。
     *
     * <p><b>同额多对多时按「日期最接近」贪心一对一</b>：配上的两侧互相带 {@code pairWith}，
     * 剩下配不上的仍带 {@code PAIRABLE} 但 {@code pairWith} 为空（前端提示「有等额对手方，请逐条勾对」）。
     * 配对只影响提示，<b>不排除任何一条</b>。</p>
     */
    private void markPairs(List<BankOpenItemView> bookItems, List<BankOpenItemView> bankItems) {
        Map<String, List<BankOpenItemView>> bookByKey = new LinkedHashMap<>();
        for (BankOpenItemView item : bookItems) {
            bookByKey.computeIfAbsent(sameValueKey(item), k -> new ArrayList<>()).add(item);
        }
        Map<String, List<BankOpenItemView>> bankByKey = new LinkedHashMap<>();
        for (BankOpenItemView item : bankItems) {
            bankByKey.computeIfAbsent(sameValueKey(item), k -> new ArrayList<>()).add(item);
        }
        for (Map.Entry<String, List<BankOpenItemView>> entry : bookByKey.entrySet()) {
            List<BankOpenItemView> banks = bankByKey.get(entry.getKey());
            if (banks == null || banks.isEmpty()) {
                continue;
            }
            List<BankOpenItemView> books = entry.getValue();
            for (BankOpenItemView item : books) {
                item.getFlags().add(BankOpenItemView.FLAG_PAIRABLE);
            }
            for (BankOpenItemView item : banks) {
                item.getFlags().add(BankOpenItemView.FLAG_PAIRABLE);
            }
            greedyPair(books, banks);
        }
    }

    private record PairCandidate(BankOpenItemView book, BankOpenItemView bank, long distance) {
    }

    private void greedyPair(List<BankOpenItemView> books, List<BankOpenItemView> banks) {
        List<PairCandidate> candidates = new ArrayList<>(books.size() * banks.size());
        for (BankOpenItemView book : books) {
            for (BankOpenItemView bank : banks) {
                long distance = Math.abs(ChronoUnit.DAYS.between(book.getDate(), bank.getDate()));
                candidates.add(new PairCandidate(book, bank, distance));
            }
        }
        candidates.sort(Comparator.comparingLong(PairCandidate::distance)
                .thenComparing(c -> c.book().getLineId(), Comparator.nullsLast(Long::compareTo))
                .thenComparing(c -> c.bank().getLineId(), Comparator.nullsLast(Long::compareTo)));
        Set<Long> usedBook = new HashSet<>();
        Set<Long> usedBank = new HashSet<>();
        for (PairCandidate candidate : candidates) {
            Long bookId = candidate.book().getLineId();
            Long bankId = candidate.bank().getLineId();
            if (bookId == null || bankId == null || usedBook.contains(bookId) || usedBank.contains(bankId)) {
                continue;
            }
            candidate.book().setPairWith(refOf(candidate.bank()));
            candidate.bank().setPairWith(refOf(candidate.book()));
            usedBook.add(bookId);
            usedBank.add(bankId);
        }
    }

    /**
     * 首次出现期间与挂账期数：逐期重放未达集合（期数 ≤ 24，每期两条轻查询）。
     *
     * <p>身份用行 id；<b>不做「同一笔业务换了凭证号」的归并</b>（需要业务语义，D4 同一原则）。
     * 若某条在最早已确认期间就已未达，则 firstSeen 取最早期间，不再往前追。</p>
     */
    private void fillFirstSeen(List<FinBankStatement> confirmed, FinBankStatement target,
                               String accountCode, LocalDate t0,
                               List<BankOpenItemView> bookItems,
                               List<BankOpenItemView> bankItems) {
        Map<Long, String> bookFirst = new HashMap<>();
        Map<Long, String> bankFirst = new HashMap<>();
        List<String> timeline = new ArrayList<>();
        for (FinBankStatement statement : confirmed) {
            timeline.add(statement.getPeriod());
            if (statement.getPeriod().compareTo(target.getPeriod()) > 0) {
                continue;
            }
            LocalDate end = statement.periodTo();
            for (BankVoucherLineView row : lineMapper.selectBookUnmatched(accountCode, t0, end)) {
                bookFirst.putIfAbsent(row.getLineId(), statement.getPeriod());
            }
            for (FinBankStatementLine row : lineMapper.selectBankUnmatched(accountCode, t0, end)) {
                bankFirst.putIfAbsent(row.getId(), statement.getPeriod());
            }
        }
        int targetIndex = timeline.indexOf(target.getPeriod());
        for (BankOpenItemView item : bookItems) {
            applyTimeline(item, bookFirst.get(item.getLineId()), timeline, targetIndex);
        }
        for (BankOpenItemView item : bankItems) {
            applyTimeline(item, bankFirst.get(item.getLineId()), timeline, targetIndex);
        }
    }

    private void applyTimeline(BankOpenItemView item, String firstSeen,
                               List<String> timeline, int targetIndex) {
        String period = firstSeen;
        if (period == null) {
            // 理论上不会：它在当前未达集合里，至少在本期就出现过
            period = timeline.get(targetIndex);
        }
        item.setFirstSeenPeriod(period);
        int firstIndex = timeline.indexOf(period);
        item.setPeriodsOutstanding(Math.max(1, targetIndex - firstIndex + 1));
    }

    /** 最老在前 → 金额降序 → 单号升序：让最该处理的老账排最上面 */
    private void sortItems(List<BankOpenItemView> items) {
        items.sort(Comparator.comparing(BankOpenItemView::getAgeDays, Comparator.reverseOrder())
                .thenComparing(BankOpenItemView::getAmount, Comparator.reverseOrder())
                .thenComparing(item -> Objects.toString(item.getDocNo(), ""))
                .thenComparing(item -> item.getLineRef() == null ? 0 : item.getLineRef()));
    }

    // ------------------------------------------------------------------ 内部：小工具

    /** 同额判定键：方向 + 金额（两位小数，与界面显示精度一致，坑 42） */
    private String sameValueKey(BankOpenItemView item) {
        return item.getDirection() + "|" + nvl(item.getAmount())
                .setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    private String refOf(BankOpenItemView item) {
        return item.getSide() + ":" + Objects.toString(item.getDocNo(), "-")
                + "#" + (item.getLineRef() == null ? 0 : item.getLineRef());
    }

    private BankReconBoardSummaryView.Oldest oldestOf(String side, String docNo, int age,
                                                     BigDecimal amount) {
        BankReconBoardSummaryView.Oldest oldest = new BankReconBoardSummaryView.Oldest();
        oldest.setSide(side);
        oldest.setDocNo(docNo);
        oldest.setAgeDays(age);
        oldest.setAmount(scaled(amount));
        return oldest;
    }

    private String statementNoOf(FinBankStatementLine line, List<FinBankStatement> confirmed) {
        for (FinBankStatement statement : confirmed) {
            if (statement.getId().equals(line.getStatementId())) {
                return statement.getDocNo();
            }
        }
        return null;
    }

    private static int ageDays(LocalDate date, LocalDate asOf) {
        if (date == null || asOf == null) {
            return 0;
        }
        long days = ChronoUnit.DAYS.between(date, asOf);
        return days < 0 ? 0 : (int) days;
    }

    private static LocalDate monthEnd(String period) {
        LocalDate from = LocalDate.parse(period + "-01");
        return from.withDayOfMonth(from.lengthOfMonth());
    }

    private static String key(String accountCode, String period) {
        return accountCode + "|" + period;
    }

    private static BigDecimal nvl(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private static BigDecimal scaled(BigDecimal value) {
        return nvl(value).setScale(4, RoundingMode.HALF_UP);
    }
}
