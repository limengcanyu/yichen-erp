package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.constant.VoucherBizType;
import com.yichen.finance.dto.IncomeTaxPreviewView;
import com.yichen.finance.dto.IncomeTaxView;
import com.yichen.finance.dto.ProfitStatementRow;
import com.yichen.finance.dto.ProfitStatementView;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinIncomeTax;
import com.yichen.finance.entity.FinPeriod;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.mapper.FinIncomeTaxMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import com.yichen.finance.mapper.TaxSubjectBalanceMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;

/**
 * 企业所得税季度预缴（M150，设计见 {@code docs/income-tax-design.md}）。
 *
 * <p>口径（D1~D10 摘要）：
 * <ul>
 *   <li>基数<b>直接取</b>利润表「三、利润总额」的本年累计（{@code 1 月 1 日 → min(季末, 今天)}），
 *       不自己算收入减成本——两处算法必然分叉，而利润表已经处理了剔除结转凭证、未映射科目、
 *       5 开头成本类（坑 62/66/67/70）；</li>
 *   <li>应纳税额 = {@code max(0, 利润)} × 税率，四舍五入到分；亏损不预缴（D3）；</li>
 *   <li>本次应预缴 = 年累计应纳税额 − 本年已预缴（有效预缴单合计）——季度预缴是<b>累计口径</b>，
 *       按「本季利润 × 税率」算会在第二季度把第一季利润重复计一遍（D4）；</li>
 *   <li>税率<b>随单快照</b>，默认 25%，页面可改（小微 5%/10%），不建配置表（D5）；</li>
 *   <li>凭证：借 {@code 6801} 所得税费用 / 贷 {@code 2221-07} 应交企业所得税，金额 {@code signum()>0}
 *       才拼行（坑 35）；</li>
 *   <li>缴纳<b>不在这里</b>：复用 M149 的 {@code fin_tax_payment} 第五项（D7），
 *       两个缴纳入口会让「本期已缴多少」出现两个数；</li>
 *   <li>反计提红冲凭证落原期间并换 bizType（坑 206），作废日期单独存列（坑 63）。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class IncomeTaxService {

    /** 所得税费用（借方：计提时进费用，利润表「减：所得税费用」行） */
    public static final String SUBJECT_INCOME_TAX = "6801";
    /** 应交企业所得税（贷方：还欠税局多少，M150 新增） */
    public static final String SUBJECT_PAYABLE = "2221-07";

    /** 法定税率 25%；小微优惠（5%/10%）由页面改，落单据快照 */
    public static final BigDecimal DEFAULT_RATE = new BigDecimal("0.25");

    private static final int MONEY_SCALE = 2;
    private static final int AMOUNT_SCALE = 4;
    private static final int RATE_SCALE = 6;

    private static final DateTimeFormatter PERIOD_FMT = DateTimeFormatter.ofPattern("yyyy-MM");
    private static final DateTimeFormatter QUARTER_FMT = DateTimeFormatter.ofPattern("yyyy'Q'Q");
    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final String DOC_PREFIX = "IT";

    private final FinIncomeTaxMapper taxMapper;
    private final FinVoucherMapper voucherMapper;
    private final TaxSubjectBalanceMapper balanceMapper;
    private final FinanceService financeService;
    private final FinPeriodService periodService;
    private final ProfitStatementService profitStatementService;

    // ---------------------------------------------------------------- 预览

    /** 预览：本年累计利润 → 应纳税额 → 减去已预缴。只读。 */
    public IncomeTaxPreviewView preview(String period, BigDecimal taxRate) {
        YearMonth quarterEnd = quarterEnd(period);
        String quarter = quarterEnd.format(QUARTER_FMT);
        String periodKey = quarterEnd.format(PERIOD_FMT);

        IncomeTaxPreviewView v = new IncomeTaxPreviewView();
        v.setPeriod(periodKey);
        v.setQuarter(quarter);

        LocalDate asOf = asOfDate(quarterEnd);
        v.setAsOfDate(asOf);

        BigDecimal profit = yearProfit(asOf);
        v.setYearProfit(profit);
        BigDecimal taxable = profit.signum() > 0 ? profit : BigDecimal.ZERO;
        v.setTaxableProfit(taxable);

        BigDecimal rate = resolveRate(taxRate, quarter);
        v.setTaxRate(rate);

        BigDecimal taxAmount = taxable.multiply(rate).setScale(MONEY_SCALE, RoundingMode.HALF_UP);
        v.setTaxAmount(taxAmount);

        BigDecimal before = provisionedBefore(quarterEnd.getYear());
        v.setProvisionedBefore(before);

        BigDecimal current = taxAmount.subtract(before).setScale(MONEY_SCALE, RoundingMode.HALF_UP);
        v.setCurrentAmount(current.signum() > 0 ? current : BigDecimal.ZERO);

        v.setPayableBalance(nz(balanceMapper.selectCreditNet(SUBJECT_PAYABLE))
                .setScale(AMOUNT_SCALE, RoundingMode.HALF_UP));

        FinIncomeTax active = findActive(quarter);
        v.setExistingDocId(active == null ? null : active.getId());
        v.setExistingDocNo(active == null ? null : active.getDocNo());

        FinPeriod row = periodService.findByPeriod(periodKey);
        v.setPeriodClosed(row != null && "CLOSED".equals(row.getStatus()));

        if (!v.isPeriodClosed()) {
            // 先判「已缴足」再判亏损：两个都命中时，「已缴足」是更贴切的解释（本次该缴 0）
            if (current.signum() <= 0 && taxAmount.signum() > 0) {
                v.setSkipped(true);
                v.setReason("年累计应纳税额 " + money(taxAmount) + " 已预缴 "
                        + money(before) + "，本次无需预缴");
            } else if (taxable.signum() <= 0) {
                v.setSkipped(true);
                v.setReason(profit.signum() < 0
                        ? "本年累计利润总额为负 " + money(profit) + "，亏损不预缴"
                        : "本年累计利润总额为 0，没有应纳税所得额");
            } else if (current.signum() <= 0) {
                v.setSkipped(true);
                v.setReason("年累计应纳税额不足 1 分（利润 " + money(taxable) + " × 税率 "
                        + pct(rate) + "），本次无需预缴");
            }
        }
        return v;
    }

    // ---------------------------------------------------------------- 计提

    /**
     * 计提：建单 + 一条凭证（借 6801 / 贷 2221-07）。亏损 / 已缴足直接返回 {@code skipped}，不落库不出凭证。
     */
    @Transactional
    public IncomeTaxView generate(String period, BigDecimal taxRate, String remark) {
        IncomeTaxPreviewView p = preview(period, taxRate);
        if (p.isPeriodClosed()) {
            throw new BusinessException(ErrorCode.PERIOD_CLOSED,
                    "期间 " + p.getPeriod() + " 已关账，不能计提所得税");
        }
        if (p.getExistingDocId() != null) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "季度 " + p.getQuarter() + " 已有有效预缴单 " + p.getExistingDocNo() + "，请先作废再重新计提");
        }
        if (p.isSkipped()) {
            IncomeTaxView skip = new IncomeTaxView();
            skip.setPeriod(p.getPeriod());
            skip.setQuarter(p.getQuarter());
            skip.setAsOfDate(p.getAsOfDate());
            skip.setYearProfit(p.getYearProfit());
            skip.setTaxRate(p.getTaxRate());
            skip.setTaxAmount(p.getTaxAmount());
            skip.setProvisionedBefore(p.getProvisionedBefore());
            skip.setCurrentAmount(BigDecimal.ZERO);
            skip.setRemark("无需预缴：" + p.getReason());
            return skip;
        }

        // 关账检查用「计提日」判：月中预缴是常态，asOfDate 已 cap 到今天（D2）
        periodService.requireOpen(p.getAsOfDate());

        FinIncomeTax doc = new FinIncomeTax();
        doc.setId(IdWorker.getId());
        doc.setDocNo(nextDocNo());
        doc.setPeriod(p.getPeriod());
        doc.setQuarter(p.getQuarter());
        doc.setAsOfDate(p.getAsOfDate());
        doc.setYearProfit(p.getYearProfit());
        doc.setTaxRate(p.getTaxRate());
        doc.setTaxAmount(p.getTaxAmount());
        doc.setProvisionedBefore(p.getProvisionedBefore());
        doc.setCurrentAmount(p.getCurrentAmount());
        doc.setStatus(FinIncomeTax.STATUS_POSTED);
        doc.setRemark(StringUtils.hasText(remark) ? remark.trim() : null);

        FinVoucher voucher = postVoucher(doc, false);
        doc.setVoucherId(voucher.getId());
        try {
            taxMapper.insert(doc);
        } catch (DuplicateKeyException e) {
            // 并发下两张同时通过「已有有效单」检查，靠部分唯一索引兜（坑 25/52）
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "季度 " + doc.getQuarter() + " 已有有效预缴单，请刷新后重试");
        }

        log.info("M150 所得税预缴 {}：季度 {} 本年累计利润 {} × {} = 应纳 {}，已预缴 {}，本次 {}（凭证 {}）",
                doc.getDocNo(), doc.getQuarter(), nz(doc.getYearProfit()).toPlainString(),
                nz(doc.getTaxRate()).toPlainString(), nz(doc.getTaxAmount()).toPlainString(),
                nz(doc.getProvisionedBefore()).toPlainString(), nz(doc.getCurrentAmount()).toPlainString(),
                voucher.getDocNo());
        return detail(doc.getId());
    }

    // ---------------------------------------------------------------- 作废

    @Transactional
    public IncomeTaxView reverse(Long id, String reason) {
        FinIncomeTax doc = requireDoc(id);
        if (!FinIncomeTax.STATUS_POSTED.equals(doc.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "预缴单 " + doc.getDocNo() + " 已作废，不能重复作废");
        }
        periodService.requireOpen(doc.getAsOfDate());

        FinVoucher voucher = postVoucher(doc, true);
        doc.setReversedVoucherId(voucher.getId());
        doc.setStatus(FinIncomeTax.STATUS_REVERSED);
        doc.setReversedDate(LocalDate.now());
        if (StringUtils.hasText(reason)) {
            doc.setRemark(truncate((StringUtils.hasText(doc.getRemark()) ? doc.getRemark() + "；" : "")
                    + "作废：" + reason.trim(), 500));
        }
        requireUpdated(taxMapper.updateById(doc), "预缴单");

        log.info("M150 所得税预缴作废 {}：本次 {}（红冲凭证 {}）",
                doc.getDocNo(), nz(doc.getCurrentAmount()).toPlainString(), voucher.getDocNo());
        return detail(doc.getId());
    }

    // ---------------------------------------------------------------- 查询

    public IPage<IncomeTaxView> list(String period, String status, int pageNum, int pageSize) {
        LambdaQueryWrapper<FinIncomeTax> w = new LambdaQueryWrapper<FinIncomeTax>()
                .eq(StringUtils.hasText(period), FinIncomeTax::getPeriod, normalizedPeriod(period))
                .eq(StringUtils.hasText(status), FinIncomeTax::getStatus, status)
                .orderByDesc(FinIncomeTax::getQuarter)
                .orderByDesc(FinIncomeTax::getId);
        IPage<FinIncomeTax> page = taxMapper.selectPage(new Page<>(pageNum, pageSize), w);
        Page<IncomeTaxView> out = new Page<>(page.getCurrent(), page.getSize(), page.getTotal());
        out.setRecords(page.getRecords().stream().map(this::of).toList());
        return out;
    }

    /**
     * 列表按「所属期间」过滤：单据存的是<b>季末月</b>（2027-03），用户选的是申报月（2027-01/02/03 都指向 2027Q1）。
     * 不归一化 → 页面默认本月（2027-01）查不到自己的预缴单，台账显示「还没有做过所得税预缴」而实际有单
     * （与坑 58 同族：存储口径与展示口径必须对齐，preview / generate 都已归一化）。
     */
    private static String normalizedPeriod(String period) {
        if (!StringUtils.hasText(period)) return period;
        // 非法格式由 parsePeriod 抛 10001 提示，不静默放过（否则查不到还以为没单）
        return quarterEnd(period).format(PERIOD_FMT);
    }

    public IncomeTaxView detail(Long id) {
        return of(requireDoc(id));
    }

    /** 季度内有效预缴单（预览与关账检查共用；同一季度最多一张，DDL 部分唯一索引保证） */
    public FinIncomeTax findActive(String quarter) {
        return taxMapper.selectOne(new LambdaQueryWrapper<FinIncomeTax>()
                .eq(FinIncomeTax::getQuarter, quarter)
                .eq(FinIncomeTax::getStatus, FinIncomeTax.STATUS_POSTED)
                .last("LIMIT 1"));
    }

    /** 本年度已预缴累计（有效单的 {@code current_amount} 之和） */
    public BigDecimal provisionedBefore(int year) {
        String prefix = year + "Q";
        List<FinIncomeTax> rows = taxMapper.selectList(new LambdaQueryWrapper<FinIncomeTax>()
                .likeRight(FinIncomeTax::getQuarter, prefix)
                .eq(FinIncomeTax::getStatus, FinIncomeTax.STATUS_POSTED));
        BigDecimal sum = BigDecimal.ZERO;
        for (FinIncomeTax d : rows) {
            sum = sum.add(nz(d.getCurrentAmount()));
        }
        return sum.setScale(AMOUNT_SCALE, RoundingMode.HALF_UP);
    }

    /** 本年累计利润总额（取利润表，D1；组合取数必须传 checkFuture=false，坑 70） */
    public BigDecimal yearProfit(LocalDate asOf) {
        LocalDate begin = asOf.withDayOfYear(1);
        ProfitStatementView ps = profitStatementService.build(begin, asOf, false);
        for (ProfitStatementRow r : ps.getRows()) {
            if ("TOTAL_PROFIT".equals(r.getKey())) {
                return nz(r.getCurrent()).setScale(AMOUNT_SCALE, RoundingMode.HALF_UP);
            }
        }
        return BigDecimal.ZERO;
    }

    /**
     * 税率取值：调用方给了就用调用方的（页面可改）；否则退回「最近一张有效预缴单的快照」，
     * 再退回 25%。与 M148「上单快照 → 默认」同款（D5）。
     */
    private BigDecimal resolveRate(BigDecimal given, String quarter) {
        BigDecimal rate = given;
        if (rate == null) {
            FinIncomeTax last = taxMapper.selectOne(new LambdaQueryWrapper<FinIncomeTax>()
                    .eq(FinIncomeTax::getStatus, FinIncomeTax.STATUS_POSTED)
                    .orderByDesc(FinIncomeTax::getQuarter)
                    .last("LIMIT 1"));
            rate = last == null ? null : last.getTaxRate();
        }
        if (rate == null) {
            rate = DEFAULT_RATE;
        }
        if (rate.signum() <= 0 || rate.compareTo(BigDecimal.ONE) > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "所得税率应在 (0, 1] 之间，收到 " + rate.toPlainString());
        }
        return rate.setScale(RATE_SCALE, RoundingMode.HALF_UP);
    }

    // ---------------------------------------------------------------- 实体 → 视图

    /**
     * 实体 → 视图。列表与详情共用这一个出口（坑 58：两个出口各写一遍，
     * 早晚会有一个显示 id、一个显示单号）。
     */
    private IncomeTaxView of(FinIncomeTax doc) {
        IncomeTaxView v = new IncomeTaxView();
        v.setId(doc.getId());
        v.setDocNo(doc.getDocNo());
        v.setPeriod(doc.getPeriod());
        v.setQuarter(doc.getQuarter());
        v.setAsOfDate(doc.getAsOfDate());
        v.setYearProfit(doc.getYearProfit());
        v.setTaxRate(doc.getTaxRate());
        v.setTaxAmount(doc.getTaxAmount());
        v.setProvisionedBefore(doc.getProvisionedBefore());
        v.setCurrentAmount(doc.getCurrentAmount());
        v.setVoucherId(doc.getVoucherId());
        v.setVoucherNo(voucherNo(doc.getVoucherId()));
        v.setStatus(doc.getStatus());
        v.setReversedVoucherId(doc.getReversedVoucherId());
        v.setReversedVoucherNo(voucherNo(doc.getReversedVoucherId()));
        v.setReversedDate(doc.getReversedDate());
        v.setRemark(doc.getRemark());
        return v;
    }

    // ---------------------------------------------------------------- 凭证

    /** 计提：借 6801 所得税费用 / 贷 2221-07 应交企业所得税；反做借贷互换 */
    private FinVoucher postVoucher(FinIncomeTax doc, boolean reversal) {
        String summary = (reversal ? "所得税预缴作废 " : "计提所得税 ") + doc.getQuarter();
        VoucherPostRequest req = new VoucherPostRequest();
        // 反做必须换 bizType：FinanceService.post 是「查到既有凭证就原样返回」的幂等语义（坑 206）
        req.setBizType(reversal
                ? VoucherBizType.INCOME_TAX_PROVISION_REVERSAL.name()
                : VoucherBizType.INCOME_TAX_PROVISION.name());
        req.setBizId(doc.getId());
        req.setBizNo(doc.getDocNo());
        req.setVoucherDate(doc.getAsOfDate());
        req.setRemark(StringUtils.hasText(doc.getRemark()) ? doc.getRemark() : summary);

        BigDecimal amount = nz(doc.getCurrentAmount());
        List<VoucherPostRequest.Line> lines = new ArrayList<>();
        VoucherPostRequest.Line debit = new VoucherPostRequest.Line();
        debit.setSummary(summary);
        debit.setSubjectCode(SUBJECT_INCOME_TAX);
        debit.setDebitAmount(reversal ? BigDecimal.ZERO : amount);
        debit.setCreditAmount(reversal ? amount : BigDecimal.ZERO);
        lines.add(debit);

        VoucherPostRequest.Line credit = new VoucherPostRequest.Line();
        credit.setSummary(summary);
        credit.setSubjectCode(SUBJECT_PAYABLE);
        credit.setDebitAmount(reversal ? amount : BigDecimal.ZERO);
        credit.setCreditAmount(reversal ? BigDecimal.ZERO : amount);
        lines.add(credit);

        req.setLines(lines);
        return financeService.post(req);
    }

    // ---------------------------------------------------------------- 期间 / 季度

    /**
     * 入参可传任意月，规范化为<b>季末月</b>：1~3 → 03、4~6 → 06、7~9 → 09、10~12 → 12（D2）。
     * 为什么不在「季度表」上加一张期间表：{@code fin_period} 是月表，季末月是它的子集，
     * 多一张季度期间表就多一个「关账状态」真值（坑 62）。
     */
    private static YearMonth quarterEnd(String period) {
        YearMonth ym = parsePeriod(period);
        int q = (ym.getMonthValue() - 1) / 3 + 1;
        return YearMonth.of(ym.getYear(), q * 3);
    }

    /** 预缴基准日 = min(季末月末, 今天)：月中预缴不写未来凭证（与 M148 D8 同源） */
    private static LocalDate asOfDate(YearMonth quarterEnd) {
        LocalDate end = quarterEnd.atEndOfMonth();
        LocalDate today = LocalDate.now();
        return end.isAfter(today) ? today : end;
    }

    private static YearMonth parsePeriod(String period) {
        if (!StringUtils.hasText(period)) return YearMonth.now();
        try {
            return YearMonth.parse(period.trim());
        } catch (DateTimeParseException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "期间格式应为 yyyy-MM，例如 2027-01");
        }
    }

    // ---------------------------------------------------------------- 杂项

    private FinIncomeTax requireDoc(Long id) {
        FinIncomeTax doc = taxMapper.selectById(id);
        if (doc == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "所得税预缴单不存在：" + id);
        }
        return doc;
    }

    private String voucherNo(Long voucherId) {
        if (voucherId == null) return null;
        FinVoucher v = voucherMapper.selectById(voucherId);
        return v == null ? null : v.getDocNo();
    }

    private String nextDocNo() {
        String p = DOC_PREFIX + LocalDate.now().format(DOC_DATE_FMT) + "-";
        String max = taxMapper.selectMaxDocNoIncludeDeleted(p);
        int seq = 1;
        if (StringUtils.hasText(max) && max.length() > p.length()) {
            try {
                seq = Integer.parseInt(max.substring(p.length())) + 1;
            } catch (NumberFormatException ignored) {
                seq = 1;
            }
        }
        return p + String.format("%03d", seq);
    }

    private void requireUpdated(int rows, String what) {
        if (rows == 0) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, what + "已被他人修改，请刷新重试");
        }
    }

    private static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    /** 界面文案用金额：账内是 4 位小数，给用户看的必须是 2 位（坑 42：文案精度按显示口径） */
    private static String money(BigDecimal v) {
        return nz(v).setScale(MONEY_SCALE, RoundingMode.HALF_UP).toPlainString();
    }

    /** 界面文案用税率：0.25 → 25%、0.05 → 5%（用户不认识 0.25 这个说法） */
    private static String pct(BigDecimal rate) {
        return nz(rate).multiply(BigDecimal.valueOf(100)).stripTrailingZeros().toPlainString() + "%";
    }
}
