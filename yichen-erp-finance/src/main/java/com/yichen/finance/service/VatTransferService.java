package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.constant.VoucherBizType;
import com.yichen.finance.dto.VatFilingView;
import com.yichen.finance.dto.VatTransferView;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinPeriod;
import com.yichen.finance.entity.FinVatTransfer;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.mapper.FinVatTransferMapper;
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
 * 增值税月末结转（M149，设计见 {@code docs/tax-payment-design.md} D2~D4）。
 *
 * <p>把 {@code 2221-01 进项} 与 {@code 2221-02 销项} 的期间净额轧差转入 {@code 2221-06 未交增值税}：
 * 借 2221-02 销项净 / 贷 2221-01 进项净 / 差额记 2221-06（留抵时差额在借方）。这笔结转<b>不动 2221-01/02
 * 的年度累计口径</b>——底稿读的是「本期发生额」，结转只要求两者净额转到 06 去。
 *
 * <p>金额取 M147 申报底稿（D4），不重算：两处各算一次销项进项就有两个数（坑 62/70）。
 * 结转是 {@code 2221%} 树的内部转移，树内净额不变，所以底稿的「上期留抵」重算不受影响。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VatTransferService {

    /** 应交增值税-进项税额 */
    public static final String SUBJECT_INPUT = "2221-01";
    /** 应交增值税-销项税额 */
    public static final String SUBJECT_OUTPUT = "2221-02";
    /** 应交增值税-未交增值税（M149 新增） */
    public static final String SUBJECT_UNPAID = "2221-06";

    private static final BigDecimal EPS = new BigDecimal("0.005");
    private static final int AMOUNT_SCALE = 4;

    private static final DateTimeFormatter PERIOD_FMT = DateTimeFormatter.ofPattern("yyyy-MM");
    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final String DOC_PREFIX = "VT";

    private final FinVatTransferMapper transferMapper;
    private final FinVoucherMapper voucherMapper;
    private final TaxSubjectBalanceMapper balanceMapper;
    private final FinanceService financeService;
    private final FinPeriodService periodService;
    private final VatFilingService vatFilingService;

    // ---------------------------------------------------------------- 预览

    /** 预览：只算不写。给出底稿三数与「要记入 06 的额度」。 */
    public VatTransferView preview(String period) {
        return compute(period);
    }

    // ---------------------------------------------------------------- 结转

    @Transactional
    public VatTransferView transfer(String period, String remark) {
        VatTransferView p = compute(period);
        if (p.getExistingDocId() != null) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "期间 " + p.getPeriod() + " 已有有效结转单 " + p.getExistingDocNo()
                            + "，请先作废再重新结转");
        }
        if (p.isPeriodClosed()) {
            throw new BusinessException(ErrorCode.PERIOD_CLOSED,
                    "期间 " + p.getPeriod() + " 已关账，不能再做月末结转");
        }
        if (p.isSkipped()) {
            VatTransferView skipped = new VatTransferView();
            skipped.setPeriod(p.getPeriod());
            skipped.setAsOfDate(p.getAsOfDate());
            skipped.setSkipped(true);
            skipped.setReason(p.getReason());
            return skipped;
        }

        FinVatTransfer doc = new FinVatTransfer();
        doc.setId(IdWorker.getId());
        doc.setDocNo(nextDocNo());
        doc.setPeriod(p.getPeriod());
        doc.setAsOfDate(p.getAsOfDate());
        doc.setOutputNet(p.getOutputNet());
        doc.setInputNet(p.getInputNet());
        doc.setPayable(p.getPayable());
        doc.setCreditAmount(p.getCreditAmount());
        doc.setStatus(FinVatTransfer.STATUS_POSTED);
        doc.setRemark(StringUtils.hasText(remark) ? remark.trim() : null);

        FinVoucher voucher = postVoucher(doc);
        doc.setVoucherId(voucher.getId());

        try {
            transferMapper.insert(doc);
        } catch (DuplicateKeyException e) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "期间 " + p.getPeriod() + " 已有有效结转单，请刷新后查看");
        }

        log.info("M149 增值税月末结转 {}：期间 {} 销项 {} 进项 {} 应纳 {}（凭证 {}）",
                doc.getDocNo(), doc.getPeriod(), doc.getOutputNet().toPlainString(),
                doc.getInputNet().toPlainString(), doc.getPayable().toPlainString(), voucher.getDocNo());
        return detail(doc.getId());
    }

    // ---------------------------------------------------------------- 作废

    /**
     * 反结转：红冲凭证落原期间。<b>已被缴纳的部分不能反</b>——2221-06 已经被支付冲掉，
     * 反结转只能把它领成借方余额（凭空多出一笔「留抵」），所以先要求作废缴纳单。
     */
    @Transactional
    public VatTransferView reverse(Long id, String reason) {
        FinVatTransfer doc = requireDoc(id);
        if (!FinVatTransfer.STATUS_POSTED.equals(doc.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "结转单 " + doc.getDocNo() + " 已作废，不能重复作废");
        }
        periodService.requireOpen(doc.getAsOfDate());

        BigDecimal payable = nz(doc.getPayable());
        if (payable.signum() > 0) {
            BigDecimal unpaid = nz(balanceMapper.selectCreditNet(SUBJECT_UNPAID));
            if (unpaid.compareTo(payable.subtract(EPS)) < 0) {
                throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                        "未交增值税 " + SUBJECT_UNPAID + " 当前只有 " + unpaid.toPlainString()
                                + "，本次结转 " + payable.toPlainString()
                                + " 已被缴纳，请先作废对应的税款缴纳单再反结转");
            }
        }

        if (doc.getVoucherId() != null) {
            FinVoucher voucher = postReversalVoucher(doc, reason);
            doc.setReversedVoucherId(voucher.getId());
        }
        doc.setStatus(FinVatTransfer.STATUS_REVERSED);
        doc.setReversedDate(LocalDate.now());
        if (StringUtils.hasText(reason)) {
            doc.setRemark(truncate((StringUtils.hasText(doc.getRemark()) ? doc.getRemark() + "；" : "")
                    + "作废：" + reason.trim(), 500));
        }
        requireUpdated(transferMapper.updateById(doc), "结转单");

        log.info("M149 增值税月末结转作废 {}：应纳 {}（红冲凭证 {}）",
                doc.getDocNo(), payable.toPlainString(),
                doc.getReversedVoucherId() == null ? "无" : String.valueOf(doc.getReversedVoucherId()));
        return detail(doc.getId());
    }

    // ---------------------------------------------------------------- 查询

    public IPage<VatTransferView> list(String period, String status, int pageNum, int pageSize) {
        LambdaQueryWrapper<FinVatTransfer> w = new LambdaQueryWrapper<FinVatTransfer>()
                .eq(StringUtils.hasText(period), FinVatTransfer::getPeriod, period)
                .eq(StringUtils.hasText(status), FinVatTransfer::getStatus, status)
                .orderByDesc(FinVatTransfer::getPeriod)
                .orderByDesc(FinVatTransfer::getId);
        IPage<FinVatTransfer> page = transferMapper.selectPage(new Page<>(pageNum, pageSize), w);
        Page<VatTransferView> out = new Page<>(page.getCurrent(), page.getSize(), page.getTotal());
        out.setRecords(page.getRecords().stream().map(this::of).toList());
        return out;
    }

    public VatTransferView detail(Long id) {
        return of(requireDoc(id));
    }

    /**
     * 实体 → 视图。列表与详情<b>共用这一个出口</b>：挂在实体上的展示字段（凭证号 / 红冲凭证号）
     * 只要有一个出口漏了，就会出现「列表显示单号、详情显示 id」的两副面孔（坑 58）。
     */
    private VatTransferView of(FinVatTransfer doc) {
        VatTransferView v = new VatTransferView();
        v.setId(doc.getId());
        v.setDocNo(doc.getDocNo());
        v.setPeriod(doc.getPeriod());
        v.setAsOfDate(doc.getAsOfDate());
        v.setOutputNet(doc.getOutputNet());
        v.setInputNet(doc.getInputNet());
        v.setPayable(doc.getPayable());
        v.setCreditAmount(doc.getCreditAmount());
        v.setVoucherId(doc.getVoucherId());
        v.setVoucherNo(voucherNo(doc.getVoucherId()));
        v.setStatus(doc.getStatus());
        v.setReversedVoucherId(doc.getReversedVoucherId());
        v.setReversedVoucherNo(voucherNo(doc.getReversedVoucherId()));
        v.setReversedDate(doc.getReversedDate());
        v.setRemark(doc.getRemark());
        return v;
    }

    /** 期间的有效结转单（缴纳预览与关账检查共用） */
    public FinVatTransfer findActive(String period) {
        return transferMapper.selectOne(new LambdaQueryWrapper<FinVatTransfer>()
                .eq(FinVatTransfer::getPeriod, period)
                .eq(FinVatTransfer::getStatus, FinVatTransfer.STATUS_POSTED)
                .last("LIMIT 1"));
    }

    // ---------------------------------------------------------------- 计算

    private VatTransferView compute(String period) {
        YearMonth ym = parsePeriod(period);
        String key = ym.format(PERIOD_FMT);

        // 底稿同源（D4）：销项净 / 进项净 / 应纳，不重算
        VatFilingView vat = vatFilingService.view(key);
        BigDecimal output = nz(vat.getOutputNet()).setScale(AMOUNT_SCALE, RoundingMode.HALF_UP);
        BigDecimal input = nz(vat.getInputNet()).setScale(AMOUNT_SCALE, RoundingMode.HALF_UP);
        BigDecimal payable = nz(vat.getPayable()).setScale(AMOUNT_SCALE, RoundingMode.HALF_UP);

        VatTransferView v = new VatTransferView();
        v.setPeriod(key);
        v.setAsOfDate(asOfDate(ym));
        v.setOutputNet(output);
        v.setInputNet(input);
        v.setPayable(payable);
        v.setCreditAmount(payable);
        v.setPeriodClosed(isClosed(key));

        FinVatTransfer existing = findActive(key);
        if (existing != null) {
            v.setExistingDocId(existing.getId());
            v.setExistingDocNo(existing.getDocNo());
        }

        if (ym.isAfter(YearMonth.now())) {
            v.setSkipped(true);
            v.setReason("期间 " + key + " 尚未开始，不能做月末结转");
        } else if (output.signum() == 0 && input.signum() == 0) {
            v.setSkipped(true);
            v.setReason("本期销项与进项都为 0，没有需要结转的增值税");
        }
        return v;
    }

    /** 结转日 = 期间月末，不超过今天（本月未过完不写未来凭证，与 M148 同款） */
    private LocalDate asOfDate(YearMonth ym) {
        LocalDate end = ym.atEndOfMonth();
        LocalDate today = LocalDate.now();
        return end.isAfter(today) ? today : end;
    }

    private boolean isClosed(String period) {
        FinPeriod row = periodService.findByPeriod(period);
        return row != null && "CLOSED".equals(row.getStatus());
    }

    // ---------------------------------------------------------------- 凭证

    /**
     * 结转凭证：把 2221-01/02 的期间净额清零、差额记 2221-06。
     *
     * <p>方向一律按「当前净额的反向」推：2221-02 净额是贷方 {@code output}，清零就借 {@code output}
     * （输出为负则贷）；2221-01 净额是借方 {@code input}，清零就贷 {@code input}（负数则借）。
     * 差额 {@code payable} 记 2221-06：正数贷（未交）、负数借（留抵）。三行天然平衡。
     */
    private FinVoucher postVoucher(FinVatTransfer doc) {
        String summary = "增值税月末结转 " + doc.getPeriod();
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(VoucherBizType.VAT_TRANSFER.name());
        req.setBizId(doc.getId());
        req.setBizNo(doc.getDocNo());
        req.setVoucherDate(doc.getAsOfDate());
        req.setRemark(StringUtils.hasText(doc.getRemark()) ? doc.getRemark() : summary);
        req.setLines(buildLines(doc, summary, false));
        return financeService.post(req);
    }

    private FinVoucher postReversalVoucher(FinVatTransfer doc, String reason) {
        String summary = "增值税月末结转作废 " + doc.getPeriod();
        VoucherPostRequest req = new VoucherPostRequest();
        // 必须换 bizType（坑 206：post 是「查到既有凭证就原样返回」的幂等语义）
        req.setBizType(VoucherBizType.VAT_TRANSFER_REVERSAL.name());
        req.setBizId(doc.getId());
        req.setBizNo(doc.getDocNo());
        req.setVoucherDate(doc.getAsOfDate());
        req.setRemark(StringUtils.hasText(reason) ? reason.trim() : summary);
        req.setLines(buildLines(doc, summary, true));
        return financeService.post(req);
    }

    private List<VoucherPostRequest.Line> buildLines(FinVatTransfer doc, String summary, boolean reversal) {
        BigDecimal output = nz(doc.getOutputNet());
        BigDecimal input = nz(doc.getInputNet());
        BigDecimal payable = nz(doc.getPayable());

        // 三行的「借方正数」语义：> 0 借、< 0 贷
        BigDecimal outDebit = output;                       // 借 销项净额
        BigDecimal inDebit = input.negate();                // 贷 进项净额
        BigDecimal unpaidDebit = payable.negate();          // 贷 差额（留抵时为借）
        if (reversal) {
            outDebit = outDebit.negate();
            inDebit = inDebit.negate();
            unpaidDebit = unpaidDebit.negate();
        }

        List<VoucherPostRequest.Line> lines = new ArrayList<>();
        addSigned(lines, summary, SUBJECT_OUTPUT, outDebit);
        addSigned(lines, summary, SUBJECT_INPUT, inDebit);
        addSigned(lines, summary, SUBJECT_UNPAID, unpaidDebit);
        return lines;
    }

    /** signedDebit &gt; 0 记借方、&lt; 0 记贷方、≈ 0 不拼行（坑 35：0 金额分录会被 post 拒） */
    private void addSigned(List<VoucherPostRequest.Line> lines, String summary, String code, BigDecimal signedDebit) {
        if (signedDebit.abs().compareTo(EPS) < 0) {
            return;
        }
        VoucherPostRequest.Line l = new VoucherPostRequest.Line();
        l.setSummary(summary);
        l.setSubjectCode(code);
        l.setDebitAmount(signedDebit.signum() > 0 ? signedDebit : BigDecimal.ZERO);
        l.setCreditAmount(signedDebit.signum() < 0 ? signedDebit.negate() : BigDecimal.ZERO);
        lines.add(l);
    }

    // ---------------------------------------------------------------- 杂项

    private FinVatTransfer requireDoc(Long id) {
        FinVatTransfer doc = transferMapper.selectById(id);
        if (doc == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "增值税结转单不存在：" + id);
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
        String max = transferMapper.selectMaxDocNoIncludeDeleted(p);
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
