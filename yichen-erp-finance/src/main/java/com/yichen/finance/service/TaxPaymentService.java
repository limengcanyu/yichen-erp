package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.constant.VoucherBizType;
import com.yichen.finance.dto.TaxPaymentPreviewView;
import com.yichen.finance.dto.TaxPaymentView;
import com.yichen.finance.dto.VatFilingView;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinPeriod;
import com.yichen.finance.entity.FinTaxPayment;
import com.yichen.finance.entity.FinVatTransfer;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.mapper.FinTaxPaymentMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import com.yichen.finance.mapper.TaxSubjectBalanceMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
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
 * 税款缴纳（M149，设计见 {@code docs/tax-payment-design.md} D5~D7）。
 *
 * <p>一条凭证：借 {@code 2221-06} 未交增值税 + 借 {@code 2221-03/04/05} 附加三项
 * / 贷 {@code 1001|1002}。四项金额一律<b>按科目余额驱动</b>并校验不超额——
 * 计提回答「该提多少」，缴纳回答「实际付出去多少」，两者本来可以不一一对应
 * （分次缴、跨期缴、只缴附加税）。
 *
 * <p>同期间允许多次缴纳，所以没有期间唯一索引：余额校验天然挡住超额，并发靠
 * {@code requireUpdated} 与凭证幂等（坑 52）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TaxPaymentService {

    /** 应交增值税-未交增值税 */
    public static final String SUBJECT_UNPAID = VatTransferService.SUBJECT_UNPAID;
    /** 应交城市维护建设税 */
    public static final String SUBJECT_CITY = SurchargeProvisionService.SUBJECT_CITY;
    /** 应交教育费附加 */
    public static final String SUBJECT_EDU = SurchargeProvisionService.SUBJECT_EDU;
    /** 应交地方教育附加 */
    public static final String SUBJECT_LOCAL_EDU = SurchargeProvisionService.SUBJECT_LOCAL_EDU;
    /** 应交企业所得税（M150 加）：季度预缴计提后挂在这里，缴纳时冲平 */
    public static final String SUBJECT_INCOME_TAX = IncomeTaxService.SUBJECT_PAYABLE;
    /** 库存现金 */
    public static final String SUBJECT_CASH = "1001";
    /** 银行存款 */
    public static final String SUBJECT_BANK = "1002";

    private static final BigDecimal EPS = new BigDecimal("0.005");
    private static final int MONEY_SCALE = 2;
    private static final int AMOUNT_SCALE = 4;

    private static final DateTimeFormatter PERIOD_FMT = DateTimeFormatter.ofPattern("yyyy-MM");
    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final String DOC_PREFIX = "TF";

    private final FinTaxPaymentMapper paymentMapper;
    private final FinVoucherMapper voucherMapper;
    private final TaxSubjectBalanceMapper balanceMapper;
    private final FinanceService financeService;
    private final FinPeriodService periodService;
    private final VatTransferService vatTransferService;
    private final VatFilingService vatFilingService;

    // ---------------------------------------------------------------- 预览

    /** 预览：五个科目的贷方余额（还挂着多少）+ 本期已缴 + 本期是否已结转。只读。 */
    public TaxPaymentPreviewView preview(String period) {
        YearMonth ym = parsePeriod(period);
        String key = ym.format(PERIOD_FMT);

        TaxPaymentPreviewView v = new TaxPaymentPreviewView();
        v.setPeriod(key);

        BigDecimal vat = nz(balanceMapper.selectCreditNet(SUBJECT_UNPAID)).setScale(AMOUNT_SCALE, RoundingMode.HALF_UP);
        BigDecimal city = nz(balanceMapper.selectCreditNet(SUBJECT_CITY)).setScale(AMOUNT_SCALE, RoundingMode.HALF_UP);
        BigDecimal edu = nz(balanceMapper.selectCreditNet(SUBJECT_EDU)).setScale(AMOUNT_SCALE, RoundingMode.HALF_UP);
        BigDecimal localEdu = nz(balanceMapper.selectCreditNet(SUBJECT_LOCAL_EDU))
                .setScale(AMOUNT_SCALE, RoundingMode.HALF_UP);
        BigDecimal incomeTax = nz(balanceMapper.selectCreditNet(SUBJECT_INCOME_TAX))
                .setScale(AMOUNT_SCALE, RoundingMode.HALF_UP);
        v.setVatBalance(vat);
        v.setCityBalance(city);
        v.setEduBalance(edu);
        v.setLocalEduBalance(localEdu);
        v.setIncomeTaxBalance(incomeTax);

        BigDecimal available = BigDecimal.ZERO;
        for (BigDecimal b : List.of(vat, city, edu, localEdu, incomeTax)) {
            if (b.signum() > 0) {
                available = available.add(b);
            }
        }
        v.setAvailableTotal(available);

        FinVatTransfer transfer = vatTransferService.findActive(key);
        v.setTransferred(transfer != null);
        v.setTransferDocNo(transfer == null ? null : transfer.getDocNo());

        VatFilingView filing = vatFilingService.view(key);
        BigDecimal payable = nz(filing.getPayable());
        v.setPayableFromFiling(payable.signum() > 0 ? payable : BigDecimal.ZERO);

        List<FinTaxPayment> paid = listPosted(key);
        BigDecimal paidVat = BigDecimal.ZERO;
        BigDecimal paidCity = BigDecimal.ZERO;
        BigDecimal paidEdu = BigDecimal.ZERO;
        BigDecimal paidLocalEdu = BigDecimal.ZERO;
        BigDecimal paidIncomeTax = BigDecimal.ZERO;
        BigDecimal paidTotal = BigDecimal.ZERO;
        for (FinTaxPayment p : paid) {
            paidVat = paidVat.add(nz(p.getVatAmount()));
            paidCity = paidCity.add(nz(p.getCityTax()));
            paidEdu = paidEdu.add(nz(p.getEduTax()));
            paidLocalEdu = paidLocalEdu.add(nz(p.getLocalEduTax()));
            paidIncomeTax = paidIncomeTax.add(nz(p.getIncomeTaxAmount()));
            paidTotal = paidTotal.add(nz(p.getTotalAmount()));
        }
        v.setPaidVat(paidVat);
        v.setPaidCity(paidCity);
        v.setPaidEdu(paidEdu);
        v.setPaidLocalEdu(paidLocalEdu);
        v.setPaidIncomeTax(paidIncomeTax);
        v.setPaidTotal(paidTotal);

        FinPeriod row = periodService.findByPeriod(key);
        v.setPeriodClosed(row != null && "CLOSED".equals(row.getStatus()));
        return v;
    }

    // ---------------------------------------------------------------- 缴纳

    /**
     * 缴纳：建单 + 一条凭证。五项金额按「本次缴多少」传，校验不得超过各科目当前贷方余额
     * （D5：按余额驱动，不关联计提单；M150 起加企业所得税第五项，D7 一个缴纳入口）。
     */
    @Transactional
    public TaxPaymentView pay(String period, LocalDate payDate, String payMethod,
                              BigDecimal vatAmount, BigDecimal cityTax,
                              BigDecimal eduTax, BigDecimal localEduTax,
                              BigDecimal incomeTax, String remark) {
        YearMonth ym = parsePeriod(period);
        String key = ym.format(PERIOD_FMT);
        LocalDate date = payDate == null ? LocalDate.now() : payDate;
        periodService.requireOpen(date);

        String method = StringUtils.hasText(payMethod) ? payMethod.trim().toUpperCase() : FinTaxPayment.METHOD_BANK;
        if (!FinTaxPayment.METHOD_CASH.equals(method) && !FinTaxPayment.METHOD_BANK.equals(method)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "缴款方式只能是 CASH 或 BANK");
        }

        BigDecimal vat = money(vatAmount);
        BigDecimal city = money(cityTax);
        BigDecimal edu = money(eduTax);
        BigDecimal localEdu = money(localEduTax);
        BigDecimal income = money(incomeTax);
        for (BigDecimal v : List.of(vat, city, edu, localEdu, income)) {
            if (v.signum() < 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "缴纳金额不能为负数");
            }
        }
        BigDecimal total = vat.add(city).add(edu).add(localEdu).add(income);
        if (total.signum() <= 0) {
            // 五项全 0 没有任何业务意义（坑 35/60：0 金额凭证会被 post 拒）
            throw new BusinessException(ErrorCode.PARAM_ERROR, "五项缴纳金额都为 0，没有可缴纳的税款");
        }

        assertWithin(vat, SUBJECT_UNPAID, "应交增值税-未交增值税", "增值税",
                "请先做月末结转或核对已缴金额");
        assertWithin(city, SUBJECT_CITY, "应交城市维护建设税", "城建税",
                "请先做月末结转或核对已缴金额");
        assertWithin(edu, SUBJECT_EDU, "应交教育费附加", "教育费附加",
                "请先做月末结转或核对已缴金额");
        assertWithin(localEdu, SUBJECT_LOCAL_EDU, "应交地方教育附加", "地方教育附加",
                "请先做月末结转或核对已缴金额");
        assertWithin(income, SUBJECT_INCOME_TAX, "应交企业所得税", "企业所得税",
                "请先到「企业所得税」页面做季度预缴或核对已缴金额");

        FinTaxPayment doc = new FinTaxPayment();
        doc.setId(IdWorker.getId());
        doc.setDocNo(nextDocNo());
        doc.setPeriod(key);
        doc.setPayDate(date);
        doc.setPayMethod(method);
        doc.setVatAmount(vat);
        doc.setCityTax(city);
        doc.setEduTax(edu);
        doc.setLocalEduTax(localEdu);
        doc.setIncomeTaxAmount(income);
        doc.setTotalAmount(total);
        doc.setStatus(FinTaxPayment.STATUS_POSTED);
        doc.setRemark(StringUtils.hasText(remark) ? remark.trim() : null);

        FinVoucher voucher = postVoucher(doc, false);
        doc.setVoucherId(voucher.getId());
        paymentMapper.insert(doc);

        log.info("M149 税款缴纳 {}：期间 {} 增值税 {} 附加 {} 所得税 {} 合计 {}（凭证 {}）",
                doc.getDocNo(), doc.getPeriod(), vat.toPlainString(),
                city.add(edu).add(localEdu).toPlainString(), income.toPlainString(),
                total.toPlainString(), voucher.getDocNo());
        return detail(doc.getId());
    }

    // ---------------------------------------------------------------- 作废

    @Transactional
    public TaxPaymentView reverse(Long id, String reason) {
        FinTaxPayment doc = requireDoc(id);
        if (!FinTaxPayment.STATUS_POSTED.equals(doc.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "缴纳单 " + doc.getDocNo() + " 已作废，不能重复作废");
        }
        periodService.requireOpen(doc.getPayDate());

        FinVoucher voucher = postVoucher(doc, true);
        doc.setReversedVoucherId(voucher.getId());
        doc.setStatus(FinTaxPayment.STATUS_REVERSED);
        doc.setReversedDate(LocalDate.now());
        if (StringUtils.hasText(reason)) {
            doc.setRemark(truncate((StringUtils.hasText(doc.getRemark()) ? doc.getRemark() + "；" : "")
                    + "作废：" + reason.trim(), 500));
        }
        requireUpdated(paymentMapper.updateById(doc), "缴纳单");

        log.info("M149 税款缴纳作废 {}：合计 {}（红冲凭证 {}）",
                doc.getDocNo(), nz(doc.getTotalAmount()).toPlainString(), voucher.getDocNo());
        return detail(doc.getId());
    }

    // ---------------------------------------------------------------- 查询

    public IPage<TaxPaymentView> list(String period, String status, int pageNum, int pageSize) {
        LambdaQueryWrapper<FinTaxPayment> w = new LambdaQueryWrapper<FinTaxPayment>()
                .eq(StringUtils.hasText(period), FinTaxPayment::getPeriod, period)
                .eq(StringUtils.hasText(status), FinTaxPayment::getStatus, status)
                .orderByDesc(FinTaxPayment::getPeriod)
                .orderByDesc(FinTaxPayment::getId);
        IPage<FinTaxPayment> page = paymentMapper.selectPage(new Page<>(pageNum, pageSize), w);
        Page<TaxPaymentView> out = new Page<>(page.getCurrent(), page.getSize(), page.getTotal());
        out.setRecords(page.getRecords().stream().map(this::of).toList());
        return out;
    }

    public TaxPaymentView detail(Long id) {
        return of(requireDoc(id));
    }

    /**
     * 实体 → 视图。列表与详情共用这一个出口（坑 58：挂在实体上的凭证号两个出口各写一遍，
     * 早晚会有一个显示 id、一个显示单号）。
     */
    private TaxPaymentView of(FinTaxPayment doc) {
        TaxPaymentView v = new TaxPaymentView();
        v.setId(doc.getId());
        v.setDocNo(doc.getDocNo());
        v.setPeriod(doc.getPeriod());
        v.setPayDate(doc.getPayDate());
        v.setPayMethod(doc.getPayMethod());
        v.setVatAmount(doc.getVatAmount());
        v.setCityTax(doc.getCityTax());
        v.setEduTax(doc.getEduTax());
        v.setLocalEduTax(doc.getLocalEduTax());
        v.setIncomeTaxAmount(doc.getIncomeTaxAmount());
        v.setTotalAmount(doc.getTotalAmount());
        v.setVoucherId(doc.getVoucherId());
        v.setVoucherNo(voucherNo(doc.getVoucherId()));
        v.setStatus(doc.getStatus());
        v.setReversedVoucherId(doc.getReversedVoucherId());
        v.setReversedVoucherNo(voucherNo(doc.getReversedVoucherId()));
        v.setReversedDate(doc.getReversedDate());
        v.setRemark(doc.getRemark());
        return v;
    }

    /** 期间内有效缴纳单（预览汇总与关账检查共用） */
    public List<FinTaxPayment> listPosted(String period) {
        return paymentMapper.selectList(new LambdaQueryWrapper<FinTaxPayment>()
                .eq(FinTaxPayment::getPeriod, period)
                .eq(FinTaxPayment::getStatus, FinTaxPayment.STATUS_POSTED)
                .orderByAsc(FinTaxPayment::getId));
    }

    // ---------------------------------------------------------------- 凭证

    /**
     * 缴纳凭证：借五个应交科目（各自 &gt; 0 才拼行，坑 35）/ 贷现金或银行合计。
     * 反做时借贷互换。
     */
    private FinVoucher postVoucher(FinTaxPayment doc, boolean reversal) {
        String summary = (reversal ? "税款缴纳作废 " : "缴纳税款 ") + doc.getPeriod();
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(reversal ? VoucherBizType.TAX_PAYMENT_REVERSAL.name() : VoucherBizType.TAX_PAYMENT.name());
        req.setBizId(doc.getId());
        req.setBizNo(doc.getDocNo());
        req.setVoucherDate(doc.getPayDate());
        req.setRemark(StringUtils.hasText(doc.getRemark()) ? doc.getRemark() : summary);

        List<VoucherPostRequest.Line> lines = new ArrayList<>();
        addTaxLine(lines, summary, SUBJECT_UNPAID, nz(doc.getVatAmount()), reversal);
        addTaxLine(lines, summary, SUBJECT_CITY, nz(doc.getCityTax()), reversal);
        addTaxLine(lines, summary, SUBJECT_EDU, nz(doc.getEduTax()), reversal);
        addTaxLine(lines, summary, SUBJECT_LOCAL_EDU, nz(doc.getLocalEduTax()), reversal);
        addTaxLine(lines, summary, SUBJECT_INCOME_TAX, nz(doc.getIncomeTaxAmount()), reversal);

        String cash = FinTaxPayment.METHOD_CASH.equals(doc.getPayMethod()) ? SUBJECT_CASH : SUBJECT_BANK;
        BigDecimal total = nz(doc.getTotalAmount());
        VoucherPostRequest.Line l = new VoucherPostRequest.Line();
        l.setSummary(summary);
        l.setSubjectCode(cash);
        l.setDebitAmount(reversal ? total : BigDecimal.ZERO);
        l.setCreditAmount(reversal ? BigDecimal.ZERO : total);
        lines.add(l);

        req.setLines(lines);
        return financeService.post(req);
    }

    /** 正常：借 应交科目；反做：贷 应交科目 */
    private void addTaxLine(List<VoucherPostRequest.Line> lines, String summary, String code,
                            BigDecimal amount, boolean reversal) {
        if (amount.signum() <= 0) {
            return;
        }
        VoucherPostRequest.Line l = new VoucherPostRequest.Line();
        l.setSummary(summary);
        l.setSubjectCode(code);
        l.setDebitAmount(reversal ? BigDecimal.ZERO : amount);
        l.setCreditAmount(reversal ? amount : BigDecimal.ZERO);
        lines.add(l);
    }

    // ---------------------------------------------------------------- 校验

    private void assertWithin(BigDecimal amount, String code, String codeName, String what, String hint) {
        BigDecimal want = amount;
        if (want.signum() <= 0) {
            return;
        }
        BigDecimal balance = nz(balanceMapper.selectCreditNet(code)).setScale(AMOUNT_SCALE, RoundingMode.HALF_UP);
        // 容差按分取（坑 42）：恰好缴完 234 不能被算成「超额 0.005」，只有超出 1 分以上才拦
        if (want.subtract(balance).compareTo(EPS) > 0) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    codeName + "（" + code + "）当前余额 " + money(balance).toPlainString() + "，本次" + what
                            + " " + money(want).toPlainString() + " 超额；" + hint);
        }
    }

    // ---------------------------------------------------------------- 杂项

    private FinTaxPayment requireDoc(Long id) {
        FinTaxPayment doc = paymentMapper.selectById(id);
        if (doc == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "税款缴纳单不存在：" + id);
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
        String max = paymentMapper.selectMaxDocNoIncludeDeleted(p);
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

    private static BigDecimal money(BigDecimal v) {
        return nz(v).setScale(MONEY_SCALE, RoundingMode.HALF_UP);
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
