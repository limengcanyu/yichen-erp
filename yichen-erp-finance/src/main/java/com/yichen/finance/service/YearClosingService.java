package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.SubjectBalanceRow;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.dto.YearClosingView;
import com.yichen.finance.entity.FinPeriod;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.entity.FinVoucherLine;
import com.yichen.finance.mapper.FinVoucherLineMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 年度结转：年末把 4103 本年利润结平到 4104 未分配利润。
 * <p>设计见 docs/year-closing-design.md。五条口径：
 * <ol>
 *   <li>不建「会计年度」表：年度 = 自然年，从 voucher_date 现算，年度末 = {year}-12-31；</li>
 *   <li>年结状态就是一张凭证（biz_type=YEAR_CLOSING、biz_id={year}），靠 uk_fin_voucher_biz 保证一年一张；
 *       不学 OPENING 用 0 当哨兵——年结是每年一张，全用 0 第二年就撞索引；</li>
 *   <li>结转额取 4103 <b>在该年度末的时点余额</b>，不是当前余额，所以跨年按序补做也正确；</li>
 *   <li>前置四条：12 月已关账 / 12 月已结转损益 / 本年未年结 / 不存在更晚的已年结年度（禁止逆序补做）；</li>
 *   <li>反年结走逻辑删除而非置 VOID——VOID 会占住部分唯一索引，让「重新年结」撞索引（同 M33）。</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class YearClosingService {

    /** 结转来源科目：4103 本年利润（V43 种子） */
    static final String YEAR_PROFIT_CODE = "4103";
    /** 结转目标科目：4104 未分配利润（V45 种子） */
    static final String RETAINED_EARNINGS_CODE = "4104";

    /** 年度列表的「近 N 年」兜底：与 FinPeriodService.list() 的并集策略同构 */
    private static final int RECENT_YEARS = 3;

    private final FinanceService financeService;
    private final FinPeriodService periodService;
    private final ProfitTransferService profitTransferService;
    private final FinVoucherMapper voucherMapper;
    private final FinVoucherLineMapper lineMapper;

    // ---------------------------------------------------------------- 查询

    /**
     * 年度列表：近 3 年 ∪ 有凭证的年度 ∪ 已年结的年度，倒序。
     * 每一行都带好「能不能年结」与不能的原因，前端直接照抄文案，不自己拼判断。
     */
    public List<YearClosingView> list() {
        Set<Integer> years = new LinkedHashSet<>();
        int thisYear = LocalDate.now().getYear();
        for (int i = 0; i < RECENT_YEARS; i++) {
            years.add(thisYear - i);
        }
        years.addAll(voucherMapper.selectVoucherYears());
        years.addAll(yearClosingVouchers().stream().map(v -> v.getBizId().intValue()).collect(Collectors.toList()));

        Integer latestClosedYear = yearClosingVouchers().stream()
                .map(v -> v.getBizId().intValue()).max(Comparator.naturalOrder()).orElse(null);

        return years.stream()
                .sorted(Comparator.reverseOrder())
                .map(year -> build(year, latestClosedYear))
                .collect(Collectors.toList());
    }

    public YearClosingView status(Integer year) {
        Integer latestClosedYear = yearClosingVouchers().stream()
                .map(v -> v.getBizId().intValue()).max(Comparator.naturalOrder()).orElse(null);
        return build(year, latestClosedYear);
    }

    // ---------------------------------------------------------------- 年结

    @Transactional
    public YearClosingView transfer(Integer year) {
        requireYear(year);
        LocalDate yearEnd = LocalDate.of(year, 12, 31);

        // 前置 1：12 月已关账
        String december = year + "-12";
        FinPeriod decemberRow = periodService.findByPeriod(december);
        if (decemberRow == null || !"CLOSED".equals(decemberRow.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "请先关闭 " + december + "（会计期间关账）再做年度结转");
        }
        // 前置 2：12 月已结转损益
        String closingStatus = profitTransferService.status(december).getClosingStatus();
        if (closingStatus == null || "NONE".equals(closingStatus)) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "请先对 " + december + " 做期末结转损益，否则损益还挂在损益科目上");
        }
        // 前置 3：本年未年结
        FinVoucher existing = findYearClosingVoucher(year);
        if (existing != null) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    year + " 已存在年结凭证 " + existing.getDocNo() + "（已记账），如需重结请先反年结");
        }
        // 前置 4：不存在更晚的已年结年度（逆序补做会把 4103 转成借方余额，见设计 §2.3 反例）
        Integer later = yearClosingVouchers().stream()
                .map(v -> v.getBizId().intValue())
                .filter(y -> y > year)
                .max(Comparator.naturalOrder())
                .orElse(null);
        if (later != null) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    later + " 已年结，不能补做更早的 " + year + " 年度结转；请先反年结 " + later);
        }

        // 结转额：4103 在该年度末的时点余额（复用科目余额取数，不另写 SQL）
        BigDecimal yearProfit = yearProfitAt(yearEnd).setScale(4, RoundingMode.HALF_UP);
        if (yearProfit.signum() == 0) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, year + " 年无利润可结转（4103 本年利润余额为 0）");
        }

        List<VoucherPostRequest.Line> lines = new ArrayList<>(2);
        BigDecimal amount = yearProfit.abs();
        boolean profit = yearProfit.signum() > 0;
        // 盈利：借 4103 / 贷 4104；亏损：借 4104 / 贷 4103
        lines.add(line(profit ? YEAR_PROFIT_CODE : RETAINED_EARNINGS_CODE, amount, BigDecimal.ZERO,
                "年度结转 " + year));
        lines.add(line(profit ? RETAINED_EARNINGS_CODE : YEAR_PROFIT_CODE, BigDecimal.ZERO, amount,
                "年度结转 " + year));

        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(FinanceService.BIZ_TYPE_YEAR_CLOSING);
        req.setBizId(year.longValue());
        req.setBizNo("年结-" + year);
        req.setVoucherDate(yearEnd);
        req.setRemark("年度结转 " + year + "（4103 本年利润 → 4104 未分配利润，金额 " + amount.toPlainString() + "）");
        req.setLines(lines);
        FinVoucher voucher = financeService.post(req);
        log.info("年度结转：{} 生成凭证 {}，金额 {}（{}）", year, voucher.getDocNo(), amount.toPlainString(),
                profit ? "盈利" : "亏损");
        return build(year, year);
    }

    // ---------------------------------------------------------------- 反年结

    @Transactional
    public YearClosingView rollback(Integer year) {
        requireYear(year);
        String december = year + "-12";
        FinPeriod decemberRow = periodService.findByPeriod(december);
        if (decemberRow == null || !"CLOSED".equals(decemberRow.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "请先恢复 " + december + " 关账，再反年结 " + year);
        }
        FinVoucher voucher = findYearClosingVoucher(year);
        if (voucher == null) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, year + " 未年结，无需反年结");
        }
        Integer latest = yearClosingVouchers().stream()
                .map(v -> v.getBizId().intValue()).max(Comparator.naturalOrder()).orElse(null);
        if (!year.equals(latest)) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "只能反年结最近一个已年结年度（当前为 " + latest + "），更早年度请依次反年结");
        }
        // 逻辑删除而非置 VOID：见类注释第 5 条
        lineMapper.delete(new LambdaQueryWrapper<FinVoucherLine>()
                .eq(FinVoucherLine::getVoucherId, voucher.getId()));
        voucherMapper.deleteById(voucher.getId());
        log.info("反年结：{} 逻辑删除凭证 {}", year, voucher.getDocNo());
        return build(year, null);
    }

    // ---------------------------------------------------------------- 供其它服务复用

    /** 按 biz_type + biz_id 取年结凭证（BaseMapper 默认带 deleted = FALSE） */
    private FinVoucher findYearClosingVoucher(Integer year) {
        if (year == null) {
            return null;
        }
        return voucherMapper.selectOne(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, FinanceService.BIZ_TYPE_YEAR_CLOSING)
                .eq(FinVoucher::getBizId, year.longValue())
                .last("LIMIT 1"));
    }

    // ---------------------------------------------------------------- 内部

    private YearClosingView build(Integer year, Integer latestClosedYear) {
        YearClosingView view = new YearClosingView();
        view.setYear(year);
        String december = year + "-12";
        FinPeriod decemberRow = periodService.findByPeriod(december);
        boolean closed = decemberRow != null && "CLOSED".equals(decemberRow.getStatus());
        view.setDecemberClosed(closed);
        String closingStatus = profitTransferService.status(december).getClosingStatus();
        boolean transferred = closingStatus != null && !"NONE".equals(closingStatus);
        view.setDecemberTransferred(transferred);
        view.setYearProfit(yearProfitAt(LocalDate.of(year, 12, 31)).setScale(4, RoundingMode.HALF_UP));

        FinVoucher voucher = findYearClosingVoucher(year);
        if (voucher != null) {
            view.setStatus("POSTED");
            view.setVoucherNo(voucher.getDocNo());
            view.setVoucherDate(voucher.getVoucherDate());
            view.setAmount(nvl(voucher.getTotalDebit()));
            view.setLineCount(lineMapper.selectCount(new LambdaQueryWrapper<FinVoucherLine>()
                    .eq(FinVoucherLine::getVoucherId, voucher.getId())).intValue());
            view.setClosable(false);
            view.setBlockedReason("已年结（" + voucher.getDocNo() + "），如需重结请先反年结");
            return view;
        }

        // 未年结：按前置顺序算「为什么不能结」，第一条不满足的就是原因
        if (!closed) {
            view.setBlockedReason("请先关闭 " + december + "（会计期间关账）");
        } else if (!transferred) {
            view.setBlockedReason("请先对 " + december + " 做期末结转损益");
        } else if (view.getYearProfit().signum() == 0) {
            view.setBlockedReason(year + " 年无利润可结转（4103 余额为 0）");
        } else if (latestClosedYear != null && latestClosedYear > year) {
            view.setBlockedReason(latestClosedYear + " 已年结，请先反年结 " + latestClosedYear + " 再补做 " + year);
        } else {
            view.setClosable(true);
        }
        return view;
    }

    /** 4103 截至 endDate 的时点余额（正=累计盈利，负=累计亏损）；subjectBalance 已按科目方向归一 */
    private BigDecimal yearProfitAt(LocalDate endDate) {
        List<SubjectBalanceRow> rows = financeService.subjectBalance(null, endDate);
        return rows.stream()
                .filter(r -> YEAR_PROFIT_CODE.equals(r.getSubjectCode()))
                .map(r -> nvl(r.getBalance()))
                .findFirst()
                .orElse(BigDecimal.ZERO);
    }

    /** 全部年结凭证（含 biz_id，用于算年度列表与「最近一个已年结年度」） */
    private List<FinVoucher> yearClosingVouchers() {
        return voucherMapper.selectList(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, FinanceService.BIZ_TYPE_YEAR_CLOSING));
    }

    private void requireYear(Integer year) {
        if (year == null || year < 1900 || year > 9999) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "年度不合法：" + year);
        }
        if (year > LocalDate.now().getYear()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "不能对未到年度做结转：" + year);
        }
    }

    private VoucherPostRequest.Line line(String subjectCode, BigDecimal debit, BigDecimal credit, String summary) {
        VoucherPostRequest.Line line = new VoucherPostRequest.Line();
        line.setSummary(summary);
        line.setSubjectCode(subjectCode);
        line.setDebitAmount(debit);
        line.setCreditAmount(credit);
        return line;
    }

    private static BigDecimal nvl(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}
