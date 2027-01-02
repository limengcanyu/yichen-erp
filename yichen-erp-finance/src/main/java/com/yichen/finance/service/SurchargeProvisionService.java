package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.constant.VoucherBizType;
import com.yichen.finance.dto.SurchargeDocView;
import com.yichen.finance.dto.SurchargePreviewView;
import com.yichen.finance.dto.VatFilingView;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinPeriod;
import com.yichen.finance.entity.FinSurchargeProvision;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.mapper.FinSurchargeProvisionMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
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
import java.util.List;
import java.util.Set;

/**
 * 附加税费计提（M148，设计见 {@code docs/surcharge-provision-design.md}）。
 *
 * <p>增值税算完要交税，城建税与两项教育费附加按应纳额的比例再交一次——这一步之前系统里完全没有：
 * 6403 税金及附加 V59 就种下了但零行发生额，2221 下没有三个附加税子科目，关账清单里也没有检查项。
 *
 * <p>口径（D1~D10 摘要）：
 * <ul>
 *   <li>基数 <b>直接读</b>同期 M147 申报底稿的应纳额（{@code payable}）正数部分，不重算销项进项——
 *       申报表主表第 20 行与账上是同一个数，两处各算一次就会有两个数（坑 62 同源）；</li>
 *   <li>三个税率<b>落单据快照</b>（改配置不影响已出单据）：城建税率按纳税人所在地 7%/5%/1%，教育 3%、地方 2%；
 *       M149 起默认值取自税率配置（{@code fin_surcharge_rate}），没配则退回「上一张计提单的城建税率 → 7%」；</li>
 *   <li>一张单 = 借 {@code 6403} 合计 1 行 + 贷 {@code 2221-03/04/05}，三项<b>各自取整到分</b>后再相加
 *       （先加总再取整会让「合计 = Σ 三项」这条恒等式在页面上差 1 分）；</li>
 *   <li>应纳 ≤ 0（留抵）或三项各自取整后都为 0 → 不建单不出凭证，返回 {@code skipped} + 原因
 *       （0 金额分录会被 {@code FinanceService.post} 拒，坑 35/60）；</li>
 *   <li>反计提红冲凭证落原期间并换 bizType（坑 206），作废日期单独存列（坑 63）。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SurchargeProvisionService {

    /** 税金及附加（借方：计提时进费用） */
    public static final String SUBJECT_SURCHARGE = "6403";
    /** 应交城市维护建设税 */
    public static final String SUBJECT_CITY = "2221-03";
    /** 应交教育费附加 */
    public static final String SUBJECT_EDU = "2221-04";
    /** 应交地方教育附加 */
    public static final String SUBJECT_LOCAL_EDU = "2221-05";

    /** 城建税默认税率（市区 7%）；另两档 5%（县城、镇）/ 1%（其他） */
    public static final BigDecimal DEFAULT_CITY_RATE = new BigDecimal("0.07");
    /** 政策只有这三档，自定义一定会错 */
    public static final Set<BigDecimal> CITY_RATE_CHOICES =
            Set.of(new BigDecimal("0.01"), new BigDecimal("0.05"), new BigDecimal("0.07"));
    public static final BigDecimal DEFAULT_EDU_RATE = new BigDecimal("0.03");
    public static final BigDecimal DEFAULT_LOCAL_EDU_RATE = new BigDecimal("0.02");

    /** 分币级忽略阈值 */
    private static final BigDecimal EPS = new BigDecimal("0.005");
    private static final int MONEY_SCALE = 2;
    private static final int AMOUNT_SCALE = 4;
    private static final int RATE_SCALE = 6;

    private static final DateTimeFormatter PERIOD_FMT = DateTimeFormatter.ofPattern("yyyy-MM");
    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final String DOC_PREFIX = "SF";

    private final FinSurchargeProvisionMapper provisionMapper;
    private final FinVoucherMapper voucherMapper;
    private final FinanceService financeService;
    private final FinPeriodService periodService;
    private final VatFilingService vatFilingService;
    /** M149 起：三个税率有配置表了，计提页面取配置作默认值（单据仍落快照） */
    private final SurchargeRateService surchargeRateService;

    // ---------------------------------------------------------------- 预览（只读）

    /**
     * 预览：只算不写。基数是 M147 的应纳额，税率可调（页面即时重算）。
     *
     * @param cityRate 城建税率，空则取上一张计提单的快照，再没有就 7%
     */
    public SurchargePreviewView preview(String period, BigDecimal cityRate) {
        return compute(period, cityRate);
    }

    // ---------------------------------------------------------------- 计提

    /**
     * 计提：建单 + 凭证。没有可计提金额时<b>不建单</b>，返回 {@code skipped} + 原因
     * （留抵月份不该给用户一个红色报错，也不该留一张 0 元单据）。
     */
    @Transactional
    public SurchargeDocView generate(String period, BigDecimal cityRate, String remark) {
        SurchargePreviewView p = compute(period, cityRate);

        if (p.getExistingDocId() != null) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "期间 " + p.getPeriod() + " 已有有效计提单 " + p.getExistingDocNo()
                            + "，请先作废再重新计提");
        }
        if (p.isPeriodClosed()) {
            throw new BusinessException(ErrorCode.PERIOD_CLOSED,
                    "期间 " + p.getPeriod() + " 已关账，不能再计提附加税费");
        }
        if (p.isSkipped()) {
            SurchargeDocView skipped = new SurchargeDocView();
            skipped.setPeriod(p.getPeriod());
            skipped.setAsOfDate(p.getAsOfDate());
            skipped.setBaseAmount(p.getBaseAmount());
            skipped.setSkipped(true);
            skipped.setReason(p.getReason());
            return skipped;
        }

        FinSurchargeProvision doc = new FinSurchargeProvision();
        doc.setId(IdWorker.getId());
        doc.setDocNo(nextDocNo());
        doc.setPeriod(p.getPeriod());
        doc.setAsOfDate(p.getAsOfDate());
        doc.setBaseAmount(p.getBaseAmount());
        doc.setCityRate(p.getCityRate());
        doc.setCityTax(p.getCityTax());
        doc.setEduRate(p.getEduRate());
        doc.setEduTax(p.getEduTax());
        doc.setLocalEduRate(p.getLocalEduRate());
        doc.setLocalEduTax(p.getLocalEduTax());
        doc.setTotalAmount(p.getTotalAmount());
        doc.setStatus(FinSurchargeProvision.STATUS_POSTED);
        doc.setRemark(StringUtils.hasText(remark) ? remark.trim() : null);

        FinVoucher voucher = postVoucher(doc);
        doc.setVoucherId(voucher.getId());

        try {
            provisionMapper.insert(doc);
        } catch (DuplicateKeyException e) {
            // 并发第二次点击：部分唯一索引兜住（坑 25/52）
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "期间 " + p.getPeriod() + " 已有有效计提单，请刷新后查看");
        }

        log.info("M148 附加税费计提 {}：期间 {} 基数 {} 城建 {} 教育 {} 地方 {} 合计 {}（凭证 {}）",
                doc.getDocNo(), doc.getPeriod(), doc.getBaseAmount().toPlainString(),
                doc.getCityTax().toPlainString(), doc.getEduTax().toPlainString(),
                doc.getLocalEduTax().toPlainString(), doc.getTotalAmount().toPlainString(),
                voucher.getDocNo());
        return detail(doc.getId());
    }

    // ---------------------------------------------------------------- 作废（红冲）

    /**
     * 作废：红冲凭证落<b>原期间</b>，与原计提凭证同期间（与 M142/M105 同款）。
     * 代价是原期间必须未关账 —— 关账后再想改，只能先反关账。
     */
    @Transactional
    public SurchargeDocView reverse(Long id, String reason) {
        FinSurchargeProvision doc = requireDoc(id);
        if (!FinSurchargeProvision.STATUS_POSTED.equals(doc.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "计提单 " + doc.getDocNo() + " 已作废，不能重复作废");
        }
        periodService.requireOpen(doc.getAsOfDate());

        if (doc.getVoucherId() != null && nz(doc.getTotalAmount()).compareTo(EPS) > 0) {
            FinVoucher voucher = postReversalVoucher(doc, reason);
            doc.setReversedVoucherId(voucher.getId());
        }
        doc.setStatus(FinSurchargeProvision.STATUS_REVERSED);
        doc.setReversedDate(LocalDate.now());
        if (StringUtils.hasText(reason)) {
            doc.setRemark(truncate((StringUtils.hasText(doc.getRemark()) ? doc.getRemark() + "；" : "")
                    + "作废：" + reason.trim(), 500));
        }
        requireUpdated(provisionMapper.updateById(doc), "计提单");

        log.info("M148 附加税费计提作废 {}：合计 {}（红冲凭证 {}）",
                doc.getDocNo(), nz(doc.getTotalAmount()).toPlainString(),
                doc.getReversedVoucherId() == null ? "无" : String.valueOf(doc.getReversedVoucherId()));
        return detail(doc.getId());
    }

    // ---------------------------------------------------------------- 查询

    public IPage<FinSurchargeProvision> list(String period, String status, int pageNum, int pageSize) {
        LambdaQueryWrapper<FinSurchargeProvision> w = new LambdaQueryWrapper<FinSurchargeProvision>()
                .eq(StringUtils.hasText(period), FinSurchargeProvision::getPeriod, period)
                .eq(StringUtils.hasText(status), FinSurchargeProvision::getStatus, status)
                .orderByDesc(FinSurchargeProvision::getPeriod)
                .orderByDesc(FinSurchargeProvision::getId);
        return provisionMapper.selectPage(new Page<>(pageNum, pageSize), w);
    }

    public SurchargeDocView detail(Long id) {
        FinSurchargeProvision doc = requireDoc(id);
        SurchargeDocView v = new SurchargeDocView();
        v.setId(doc.getId());
        v.setDocNo(doc.getDocNo());
        v.setPeriod(doc.getPeriod());
        v.setAsOfDate(doc.getAsOfDate());
        v.setBaseAmount(doc.getBaseAmount());
        v.setCityRate(doc.getCityRate());
        v.setCityTax(doc.getCityTax());
        v.setEduRate(doc.getEduRate());
        v.setEduTax(doc.getEduTax());
        v.setLocalEduRate(doc.getLocalEduRate());
        v.setLocalEduTax(doc.getLocalEduTax());
        v.setTotalAmount(doc.getTotalAmount());
        v.setVoucherId(doc.getVoucherId());
        v.setVoucherNo(voucherNo(doc.getVoucherId()));
        v.setStatus(doc.getStatus());
        v.setReversedVoucherId(doc.getReversedVoucherId());
        v.setReversedDate(doc.getReversedDate());
        v.setRemark(doc.getRemark());
        return v;
    }

    /** 期间的有效计提单（关账检查与预览共用） */
    public FinSurchargeProvision findActive(String period) {
        return provisionMapper.selectOne(new LambdaQueryWrapper<FinSurchargeProvision>()
                .eq(FinSurchargeProvision::getPeriod, period)
                .eq(FinSurchargeProvision::getStatus, FinSurchargeProvision.STATUS_POSTED)
                .last("LIMIT 1"));
    }

    // ---------------------------------------------------------------- 计算

    /**
     * 计算本体。**不做「期间不能晚于今天」这类入口校验**（坑 70：关账检查要算的正是当期，
     * 复用时会变成硬伤），只把结论放进 {@code skipped/reason}。
     */
    private SurchargePreviewView compute(String period, BigDecimal cityRate) {
        YearMonth ym = parsePeriod(period);
        String key = ym.format(PERIOD_FMT);

        // 基数直接读 M147（D1）：两处各算一次销项就等于有两个数
        VatFilingView vat = vatFilingService.view(key);
        BigDecimal payable = nz(vat.getPayable()).setScale(AMOUNT_SCALE, RoundingMode.HALF_UP);
        BigDecimal base = payable.signum() > 0 ? payable : BigDecimal.ZERO;

        BigDecimal city = rate(cityRate, configuredOrDefault(surchargeRateService.cityRateOrNull(), lastCityRate()),
                DEFAULT_CITY_RATE);
        if (!CITY_RATE_CHOICES.contains(city.setScale(MONEY_SCALE, RoundingMode.HALF_UP))) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "城建税率只能是 7%、5% 或 1%（市区 / 县城与镇 / 其他），收到 " + city.stripTrailingZeros().toPlainString());
        }
        // 教育附加 / 地方教育附加：M149 起走税率配置（未配置即 3% / 2%，与 M148 行为一致）
        BigDecimal edu = surchargeRateService.eduRateOrDefault().setScale(RATE_SCALE, RoundingMode.HALF_UP);
        BigDecimal localEdu = surchargeRateService.localEduRateOrDefault().setScale(RATE_SCALE, RoundingMode.HALF_UP);

        // 分项各自取整到分再相加（D3）
        BigDecimal cityTax = tax(base, city);
        BigDecimal eduTax = tax(base, edu);
        BigDecimal localEduTax = tax(base, localEdu);
        BigDecimal total = cityTax.add(eduTax).add(localEduTax);

        SurchargePreviewView v = new SurchargePreviewView();
        v.setPeriod(key);
        v.setAsOfDate(asOfDate(ym));
        v.setOutputNet(nz(vat.getOutputNet()));
        v.setInputNet(nz(vat.getInputNet()));
        v.setOpeningCredit(nz(vat.getOpeningCredit()));
        v.setPayable(payable);
        v.setBaseAmount(base);
        v.setCityRate(city.setScale(RATE_SCALE, RoundingMode.HALF_UP));
        v.setCityTax(cityTax);
        v.setEduRate(edu);
        v.setEduTax(eduTax);
        v.setLocalEduRate(localEdu);
        v.setLocalEduTax(localEduTax);
        v.setTotalAmount(total);

        FinSurchargeProvision existing = findActive(key);
        if (existing != null) {
            v.setExistingDocId(existing.getId());
            v.setExistingDocNo(existing.getDocNo());
        }
        v.setPeriodClosed(isClosed(key));

        if (ym.isAfter(YearMonth.now())) {
            v.setSkipped(true);
            v.setReason("期间 " + key + " 尚未开始，不能计提附加税费");
        } else if (payable.signum() < 0) {
            v.setSkipped(true);
            v.setReason("本期增值税为留抵 " + payable.abs().toPlainString() + "，无应纳增值税，无需计提附加税费");
        } else if (payable.signum() == 0) {
            v.setSkipped(true);
            v.setReason("本期销项与进项持平，无应纳增值税，无需计提附加税费");
        } else if (total.signum() == 0) {
            v.setSkipped(true);
            v.setReason("应纳增值税 " + base.toPlainString()
                    + " 按 7%/3%/2% 计提，三项各自不足 1 分，无需计提");
        }
        return v;
    }

    /** 税额 = 基数 × 税率，四舍五入到分 */
    private BigDecimal tax(BigDecimal base, BigDecimal rate) {
        return base.multiply(rate).setScale(MONEY_SCALE, RoundingMode.HALF_UP);
    }

    /**
     * 计提基准日 = 期间期末，但不超过今天。
     *
     * <p>本月未过完时按月末计提会写出一张未来日期的凭证；会计上本月计提本来就发生在税前，
     * 所以取「今天」是更保守的选择（关账前重算时再重提一次即可）。
     */
    private LocalDate asOfDate(YearMonth ym) {
        LocalDate end = ym.atEndOfMonth();
        LocalDate today = LocalDate.now();
        return end.isAfter(today) ? today : end;
    }

    private boolean isClosed(String period) {
        FinPeriod row = periodService.findByPeriod(period);
        return row != null && "CLOSED".equals(row.getStatus());
    }

    /** 上一张计提单的城建税率（含已作废，税率是纳税人属性、不随单据作废而变） */
    private BigDecimal lastCityRate() {
        FinSurchargeProvision last = provisionMapper.selectOne(
                new LambdaQueryWrapper<FinSurchargeProvision>()
                        .isNotNull(FinSurchargeProvision::getCityRate)
                        .orderByDesc(FinSurchargeProvision::getId)
                        .last("LIMIT 1"));
        return last == null ? null : last.getCityRate();
    }

    private BigDecimal rate(BigDecimal given, BigDecimal fallback, BigDecimal byDefault) {
        BigDecimal r = given != null ? given : (fallback != null ? fallback : byDefault);
        return r.setScale(RATE_SCALE, RoundingMode.HALF_UP);
    }

    /** 配置优先、其次上一张单快照（M149 加的取值链） */
    private static BigDecimal configuredOrDefault(BigDecimal configured, BigDecimal lastDocRate) {
        return configured != null ? configured : lastDocRate;
    }

    // ---------------------------------------------------------------- 凭证

    /**
     * 计提凭证：借 6403 合计 1 行 + 贷三个应交子科目（各自 > 0 才拼行，坑 35）。
     *
     * <p>合计 = Σ 三项这条恒等式成立，是因为 total 就是三项之和，而不是「基数 × 合计税率」重新算的。
     */
    private FinVoucher postVoucher(FinSurchargeProvision doc) {
        String summary = "计提附加税费 " + doc.getPeriod();
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(VoucherBizType.SURCHARGE_PROVISION.name());
        req.setBizId(doc.getId());
        req.setBizNo(doc.getDocNo());
        req.setVoucherDate(doc.getAsOfDate());
        req.setRemark(StringUtils.hasText(doc.getRemark()) ? doc.getRemark() : summary);

        List<VoucherPostRequest.Line> lines = new java.util.ArrayList<>();
        lines.add(line(summary, SUBJECT_SURCHARGE, nz(doc.getTotalAmount()), BigDecimal.ZERO));
        addCredit(lines, summary, SUBJECT_CITY, doc.getCityTax());
        addCredit(lines, summary, SUBJECT_EDU, doc.getEduTax());
        addCredit(lines, summary, SUBJECT_LOCAL_EDU, doc.getLocalEduTax());
        req.setLines(lines);
        return financeService.post(req);
    }

    /** 反计提：借三个应交子科目 / 贷 6403 合计 */
    private FinVoucher postReversalVoucher(FinSurchargeProvision doc, String reason) {
        String summary = "附加税费计提作废 " + doc.getPeriod();
        VoucherPostRequest req = new VoucherPostRequest();
        // 必须换 bizType：FinanceService.post 是「查到既有凭证就原样返回」的幂等语义（坑 206）
        req.setBizType(VoucherBizType.SURCHARGE_PROVISION_REVERSAL.name());
        req.setBizId(doc.getId());
        req.setBizNo(doc.getDocNo());
        req.setVoucherDate(doc.getAsOfDate());
        req.setRemark(StringUtils.hasText(reason) ? reason.trim() : summary);

        List<VoucherPostRequest.Line> lines = new java.util.ArrayList<>();
        addDebit(lines, summary, SUBJECT_CITY, doc.getCityTax());
        addDebit(lines, summary, SUBJECT_EDU, doc.getEduTax());
        addDebit(lines, summary, SUBJECT_LOCAL_EDU, doc.getLocalEduTax());
        lines.add(line(summary, SUBJECT_SURCHARGE, BigDecimal.ZERO, nz(doc.getTotalAmount())));
        req.setLines(lines);
        return financeService.post(req);
    }

    private void addDebit(List<VoucherPostRequest.Line> lines, String summary, String code, BigDecimal amount) {
        if (nz(amount).signum() > 0) {
            lines.add(line(summary, code, amount, BigDecimal.ZERO));
        }
    }

    private void addCredit(List<VoucherPostRequest.Line> lines, String summary, String code, BigDecimal amount) {
        if (nz(amount).signum() > 0) {
            lines.add(line(summary, code, BigDecimal.ZERO, amount));
        }
    }

    private VoucherPostRequest.Line line(String summary, String subjectCode,
                                        BigDecimal debit, BigDecimal credit) {
        VoucherPostRequest.Line l = new VoucherPostRequest.Line();
        l.setSummary(summary);
        l.setSubjectCode(subjectCode);
        l.setDebitAmount(debit);
        l.setCreditAmount(credit);
        return l;
    }

    // ---------------------------------------------------------------- 杂项

    private FinSurchargeProvision requireDoc(Long id) {
        FinSurchargeProvision doc = provisionMapper.selectById(id);
        if (doc == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "附加税费计提单不存在：" + id);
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
        String max = provisionMapper.selectMaxDocNoIncludeDeleted(p);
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
        // updateById 更新 0 行不抛异常（坑 52），并发被抢时必须自己拦
        if (rows == 0) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, what + "已被他人修改，请刷新重试");
        }
    }

    private static YearMonth parsePeriod(String period) {
        if (!StringUtils.hasText(period)) return YearMonth.now();
        try {
            return YearMonth.parse(period.trim());
        } catch (DateTimeParseException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "期间格式应为 yyyy-MM，例如 2027-01");
        }
    }

    private static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }
}
