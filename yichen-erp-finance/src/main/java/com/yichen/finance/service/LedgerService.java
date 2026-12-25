package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.constant.VoucherBizType;
import com.yichen.finance.dto.GeneralLedgerMonthView;
import com.yichen.finance.dto.GeneralLedgerView;
import com.yichen.finance.dto.LedgerRowView;
import com.yichen.finance.dto.LedgerView;
import com.yichen.finance.dto.SubjectOptionView;
import com.yichen.finance.entity.FinAccount;
import com.yichen.finance.mapper.FinAccountMapper;
import com.yichen.finance.mapper.LedgerMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 科目明细账 + 总账（M74），只读。
 *
 * <p>口径三条硬约束（改之前先看 {@code docs/general-ledger-design.md}）：</p>
 * <ol>
 *   <li><b>与 {@code FinanceService.subjectBalance} 逐字对齐</b>：只统计 {@code POSTED}（{@code VOID} 不计入），
 *       期初 = {@code voucher_date < from} 的累计，{@code from == null} 时期初一律 0。同区间下
 *       「明细账期末余额 == 余额表期末余额」是不变量（{@code LedgerTest.closingMatchesSubjectBalance}）。</li>
 *   <li><b>结转凭证必须计入</b>：{@code PERIOD_CLOSING} / {@code YEAR_CLOSING} 不排除——明细账是全口径台账，
 *       用户要看「结转把收入结到哪去了」。<b>只有利润表（期间发生额口径）才排除结转</b>（AGENTS.md 坑 67），
 *       别照利润表把这里改坏。</li>
 *   <li><b>余额用「借−贷」原始符号滚动</b>，方向（借/贷/平）由「科目方向的符号 + category」判定，
 *       不在中途翻符号。中途翻会让「资产科目出现贷方余额」这类情况的逐行余额对不上期末。</li>
 * </ol>
 */
@Service
@RequiredArgsConstructor
public class LedgerService {

    /** 单科目单区间分录数上限：真机天花板 237 行（1405），20000 只挡「十年数据一次拉」（D6） */
    static final int MAX_ROWS = 20000;

    private static final String DIR_DEBIT = "借";
    private static final String DIR_CREDIT = "贷";
    private static final String DIR_FLAT = "平";

    private final LedgerMapper ledgerMapper;
    private final FinAccountMapper accountMapper;

    // ------------------------------------------------------------------ 明细账

    /**
     * 科目明细账：期初 + 逐笔 + 本期合计 + 本年累计 + 期末。
     *
     * @param from            起始日（含），为空 = 期初 0（与 {@code subjectBalance} 同语义）
     * @param to              截止日（含），为空 = 不限（会包含未来日期凭证）
     * @param includeChildren 是否把该编码前缀下的下级科目一并汇总
     */
    public LedgerView detail(String code, LocalDate from, LocalDate to, boolean includeChildren) {
        FinAccount account = findAccount(code);

        LedgerMapper.LedgerAggregate period = ledgerMapper.selectAggregate(code, includeChildren, from, to);
        long periodCount = period == null || period.getCnt() == null ? 0 : period.getCnt();
        assertWithinLimit(periodCount);

        if (account == null) {
            // D15：科目被删了但历史分录还在，必须能查；完全没有分录才算「不存在」
            LedgerMapper.LedgerAggregate all = ledgerMapper.selectAggregate(code, includeChildren, null, null);
            if (all == null || all.getCnt() == null || all.getCnt() == 0) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "科目不存在：" + code);
            }
        }

        List<LedgerMapper.LedgerLine> lines = ledgerMapper.selectRows(code, includeChildren, from, to);

        LedgerView view = new LedgerView();
        view.setSubjectCode(code);
        view.setIncludeChildren(includeChildren);
        view.setChildCodes(includeChildren ? childCodes(code) : List.of());
        // 未映射科目用分录冗余的 subject_name 兜底（§1.10），再不行退回编码
        view.setSubjectName(account != null ? account.getName()
                : (lines.isEmpty() ? code : lines.get(0).getSubjectName()));
        view.setCategory(account == null ? null : account.getCategory());

        boolean debitSide = debitSide(view.getCategory());
        BigDecimal opening = from == null ? BigDecimal.ZERO : net(openingBefore(code, includeChildren, from));
        BigDecimal signedOpening = toSigned(opening, debitSide);
        view.setOpeningBalance(scale(signedOpening));
        view.setOpeningDirection(direction(signedOpening, debitSide));

        BigDecimal running = opening;
        BigDecimal periodDebit = BigDecimal.ZERO;
        BigDecimal periodCredit = BigDecimal.ZERO;
        List<LedgerRowView> rows = new ArrayList<>(lines.size());
        for (LedgerMapper.LedgerLine line : lines) {
            BigDecimal debit = scale(nullToZero(line.getDebitAmount()));
            BigDecimal credit = scale(nullToZero(line.getCreditAmount()));
            running = running.add(debit).subtract(credit);
            BigDecimal signedRunning = toSigned(running, debitSide);

            LedgerRowView row = new LedgerRowView();
            row.setVoucherDate(line.getVoucherDate());
            row.setDocNo(line.getDocNo());
            row.setBizType(line.getBizType());
            row.setBizTypeName(VoucherBizType.labelOf(line.getBizType()));
            row.setBizNo(line.getBizNo());
            row.setSummary(summaryOf(line));
            row.setSubjectCode(line.getSubjectCode());
            row.setSubjectName(line.getSubjectName());
            row.setDebitAmount(debit);
            row.setCreditAmount(credit);
            row.setBalance(scale(signedRunning));
            row.setDirection(direction(signedRunning, debitSide));
            rows.add(row);

            periodDebit = periodDebit.add(debit);
            periodCredit = periodCredit.add(credit);
        }
        view.setRows(rows);
        view.setTotalRows(rows.size());
        view.setPeriodDebit(scale(periodDebit));
        view.setPeriodCredit(scale(periodCredit));
        view.setClosingBalance(scale(toSigned(running, debitSide)));
        view.setClosingDirection(direction(toSigned(running, debitSide), debitSide));

        // 本年累计：按 to 所在年度（跨年查询时「本年」取 to 的年度，D7）
        LocalDate yearTo = to == null ? LocalDate.now() : to;
        LocalDate yearFrom = yearTo.withDayOfYear(1);
        LedgerMapper.LedgerAggregate year = ledgerMapper.selectAggregate(code, includeChildren, yearFrom, yearTo);
        view.setYearFrom(yearFrom);
        view.setYearTo(yearTo);
        view.setYearDebit(scale(year == null ? BigDecimal.ZERO : nullToZero(year.getDebit())));
        view.setYearCredit(scale(year == null ? BigDecimal.ZERO : nullToZero(year.getCredit())));

        applyFuture(view, code, includeChildren, to);
        return view;
    }

    // ------------------------------------------------------------------ 总账

    /**
     * 总账：单科目按月汇总，<b>区间内每个自然月都出行</b>（无发生额则借/贷 0、余额不变）。
     * <p>
     * {@code from} 归整到月初、{@code to} 归整到月末；若月末晚于今天则 cap 到今天并给该月 {@code partial=true}
     * ——12 月还没结束时「月末余额」其实是「截至今天」，不标注就是字段名撒谎（D8）。
     */
    public GeneralLedgerView general(String code, LocalDate from, LocalDate to, boolean includeChildren) {
        FinAccount account = findAccount(code);
        if (account == null) {
            LedgerMapper.LedgerAggregate all = ledgerMapper.selectAggregate(code, includeChildren, null, null);
            if (all == null || all.getCnt() == null || all.getCnt() == 0) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "科目不存在：" + code);
            }
        }

        LocalDate today = LocalDate.now();
        LocalDate end = (to == null ? today : to);
        LocalDate start = (from == null ? end.withDayOfYear(1) : from);
        LocalDate monthStart = start.withDayOfMonth(1);
        LocalDate monthEnd = end.withDayOfMonth(end.lengthOfMonth());
        boolean capped = monthEnd.isAfter(today);
        if (capped) {
            monthEnd = today;
        }

        GeneralLedgerView view = new GeneralLedgerView();
        view.setSubjectCode(code);
        view.setIncludeChildren(includeChildren);
        view.setChildCodes(includeChildren ? childCodes(code) : List.of());
        view.setCategory(account == null ? null : account.getCategory());
        view.setAsOf(today);
        view.setFrom(monthStart);
        view.setTo(monthEnd);
        view.setSubjectName(account != null ? account.getName() : fallbackName(code, includeChildren, monthStart));

        boolean debitSide = debitSide(view.getCategory());
        BigDecimal opening = monthStart.isAfter(monthEnd)
                ? BigDecimal.ZERO : net(openingBefore(code, includeChildren, monthStart));
        BigDecimal running = opening;

        Map<String, LedgerMapper.LedgerMonthAgg> aggMap = new LinkedHashMap<>();
        if (!monthStart.isAfter(monthEnd)) {
            for (LedgerMapper.LedgerMonthAgg agg : ledgerMapper.selectMonthly(code, includeChildren, monthStart, monthEnd)) {
                aggMap.put(agg.getMonth(), agg);
            }
        }

        List<GeneralLedgerMonthView> months = new ArrayList<>();
        BigDecimal totalDebit = BigDecimal.ZERO;
        BigDecimal totalCredit = BigDecimal.ZERO;
        if (!monthStart.isAfter(monthEnd)) {
            YearMonth last = YearMonth.from(monthEnd);
            for (YearMonth ym = YearMonth.from(monthStart); !ym.isAfter(last); ym = ym.plusMonths(1)) {
                String key = ym.toString();
                LedgerMapper.LedgerMonthAgg agg = aggMap.get(key);
                BigDecimal debit = scale(agg == null ? BigDecimal.ZERO : nullToZero(agg.getDebit()));
                BigDecimal credit = scale(agg == null ? BigDecimal.ZERO : nullToZero(agg.getCredit()));

                GeneralLedgerMonthView month = new GeneralLedgerMonthView();
                month.setMonth(key);
                month.setOpeningBalance(scale(toSigned(running, debitSide)));
                month.setDebit(debit);
                month.setCredit(credit);
                BigDecimal closing = running.add(debit).subtract(credit);
                month.setClosingBalance(scale(toSigned(closing, debitSide)));
                month.setClosingDirection(direction(toSigned(closing, debitSide), debitSide));
                month.setVoucherCount(agg == null || agg.getVoucherCount() == null ? 0 : agg.getVoucherCount());
                month.setPartial(capped && ym.equals(last));
                months.add(month);

                running = closing;
                totalDebit = totalDebit.add(debit);
                totalCredit = totalCredit.add(credit);
            }
        }
        view.setMonths(months);
        view.setTotalDebit(scale(totalDebit));
        view.setTotalCredit(scale(totalCredit));
        view.setClosingBalance(scale(toSigned(running, debitSide)));
        view.setClosingDirection(direction(toSigned(running, debitSide), debitSide));

        applyFuture(view, code, includeChildren, monthEnd);
        return view;
    }

    // ------------------------------------------------------------------ 科目与字典

    /** 全部科目（含停用），供明细账下拉；不能用只含资产/负债/权益的 {@code opening/subjects}（D18） */
    public List<SubjectOptionView> subjects() {
        return accountMapper.selectList(new LambdaQueryWrapper<FinAccount>()
                        .orderByAsc(FinAccount::getCode))
                .stream()
                .map(a -> new SubjectOptionView(a.getCode(), a.getName(), a.getCategory(), a.getStatus()))
                .toList();
    }

    /** 凭证业务类型字典（D14）：后端唯一来源，未知 code 回退原码 */
    public List<Map<String, String>> bizTypes() {
        List<Map<String, String>> list = new ArrayList<>(VoucherBizType.all().size());
        for (VoucherBizType type : VoucherBizType.all()) {
            Map<String, String> item = new LinkedHashMap<>(2);
            item.put("code", type.getCode());
            item.put("name", type.getLabel());
            list.add(item);
        }
        return list;
    }

    // ------------------------------------------------------------------ 内部

    /**
     * 分录数上限守卫（D6）。抽成独立方法是为了能单测两个分支而不造两万行数据
     * （{@code LedgerTest.maxRowsGuard}）——所以这里刻意是 public。
     */
    public void assertWithinLimit(long count) {
        if (count > MAX_ROWS) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "该科目在所选期间内的分录超过 " + MAX_ROWS + " 条，请缩小期间范围");
        }
    }

    private FinAccount findAccount(String code) {
        return accountMapper.selectOne(new LambdaQueryWrapper<FinAccount>()
                .eq(FinAccount::getCode, code)
                .last("LIMIT 1"));
    }

    /** 该编码前缀下的下级科目编码（不含自身），按编码升序 */
    private List<String> childCodes(String code) {
        return accountMapper.selectList(new LambdaQueryWrapper<FinAccount>()
                        .likeRight(FinAccount::getCode, code)
                        .orderByAsc(FinAccount::getCode))
                .stream()
                .map(FinAccount::getCode)
                .filter(c -> c.length() > code.length())
                .toList();
    }

    /** {@code voucher_date < from} 的累计（期初口径） */
    private LedgerMapper.LedgerAggregate openingBefore(String code, boolean includeChildren, LocalDate from) {
        return ledgerMapper.selectAggregate(code, includeChildren, null, from.minusDays(1));
    }

    /** D17：`to` 之后该科目还有多少分录（真机 12-31 结转凭证的现实用例） */
    private void applyFuture(LedgerView view, String code, boolean includeChildren, LocalDate to) {
        if (to == null) {
            view.setFutureCount(0);
            view.setFutureDebit(BigDecimal.ZERO);
            view.setFutureCredit(BigDecimal.ZERO);
            return;
        }
        LedgerMapper.LedgerAggregate future = ledgerMapper.selectAggregate(code, includeChildren, to.plusDays(1), null);
        view.setFutureCount(future == null || future.getCnt() == null ? 0 : future.getCnt().intValue());
        view.setFutureDebit(scale(future == null ? BigDecimal.ZERO : nullToZero(future.getDebit())));
        view.setFutureCredit(scale(future == null ? BigDecimal.ZERO : nullToZero(future.getCredit())));
    }

    private void applyFuture(GeneralLedgerView view, String code, boolean includeChildren, LocalDate to) {
        LedgerMapper.LedgerAggregate future = ledgerMapper.selectAggregate(code, includeChildren, to.plusDays(1), null);
        view.setFutureCount(future == null || future.getCnt() == null ? 0 : future.getCnt().intValue());
        view.setFutureDebit(scale(future == null ? BigDecimal.ZERO : nullToZero(future.getDebit())));
        view.setFutureCredit(scale(future == null ? BigDecimal.ZERO : nullToZero(future.getCredit())));
    }

    /** 未映射科目拿名称：取一条分录的 subject_name（科目被删后仍能查历史账，D15） */
    private String fallbackName(String code, boolean includeChildren, LocalDate until) {
        List<LedgerMapper.LedgerLine> probe = ledgerMapper.selectRows(code, includeChildren, null, until);
        return probe.isEmpty() ? code : probe.get(0).getSubjectName();
    }

    /**
     * 方向规则（唯一实现处，D3）：余额列给的是<b>按科目方向的正数</b>（与 {@code subjectBalance.balance} 同口径），
     * 所以「正数 = 默认方向、负数 = 反方向、0 = 平」就够，不需要再按 category 翻。
     */
    private static String direction(BigDecimal signed, boolean debitSide) {
        if (signed == null || signed.signum() == 0) {
            return DIR_FLAT;
        }
        return (signed.signum() > 0) == debitSide ? DIR_DEBIT : DIR_CREDIT;
    }

    /** 借方科目：{@code ASSET} / {@code EXPENSE}；{@code category == null}（未映射科目）按借方处理 */
    private static boolean debitSide(String category) {
        return category == null || "ASSET".equals(category) || "EXPENSE".equals(category);
    }

    /**
     * 把「借−贷」原始滚动值换算成「科目方向的正数」：借方科目原样、贷方科目取反。
     * <p>
     * 滚动必须用原始值（避免中途方向翻转丢语义），只在输出前换算一次——这样
     * 「明细账期末 == 余额表期末」是直接相等断言，不需要在测试里按方向补偿（T3）。
     */
    private static BigDecimal toSigned(BigDecimal raw, boolean debitSide) {
        return debitSide ? raw : raw.negate();
    }

    private BigDecimal net(LedgerMapper.LedgerAggregate agg) {
        if (agg == null) {
            return BigDecimal.ZERO;
        }
        return nullToZero(agg.getDebit()).subtract(nullToZero(agg.getCredit()));
    }

    /** 摘要兜底链：分录摘要 → 业务单号 → 业务类型中文 → 凭证号（D13） */
    private String summaryOf(LedgerMapper.LedgerLine line) {
        if (line.getSummary() != null && !line.getSummary().isBlank()) {
            return line.getSummary();
        }
        if (line.getBizNo() != null && !line.getBizNo().isBlank()) {
            return line.getBizNo();
        }
        String label = VoucherBizType.labelOf(line.getBizType());
        if (label != null && !label.isBlank()) {
            return label;
        }
        return line.getDocNo();
    }

    private static BigDecimal nullToZero(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    /** 统一 4 位小数（D16：先加后舍，避免逐行四舍五入把末行余额舍偏） */
    private static BigDecimal scale(BigDecimal value) {
        return nullToZero(value).setScale(4, RoundingMode.HALF_UP);
    }
}
