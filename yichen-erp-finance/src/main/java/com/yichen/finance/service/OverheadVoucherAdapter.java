package com.yichen.finance.service;

import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.OverheadVoucherPort;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinPeriod;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.mapper.FinVoucherMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * 制造费用归集/分配的记账出口（M59-B，实现 {@link OverheadVoucherPort}）。
 *
 * <p>科目方向是会计知识，所以定在 finance 侧，inventory 只说要「归集」还是「分配」：
 * <ul>
 *   <li>归集：借 5101 制造费用 / 贷 明细科目（车间水电 6602、折旧 1602 等，由用户填的 6 开头科目决定）；</li>
 *   <li>分配：借 5002 生产成本差异 / 贷 5101 制造费用。</li>
 * </ul>
 *
 * <p>分配记 5002 而不是 5001：成本重估凭证（{@link CostAdjustVoucherPoster}）的分录是
 * 「借 1405 / 借 6401 / 贷 5002」，分配记 5001 会让 5001 挂借方、5002 挂贷方各自留残额（设计 D7）。
 */
@Service
@RequiredArgsConstructor
public class OverheadVoucherAdapter implements OverheadVoucherPort {

    static final String BIZ_TYPE_COLLECT = "OVERHEAD_COLLECT";
    static final String BIZ_TYPE_ALLOC = "OVERHEAD_ALLOC";

    private static final String OVERHEAD = "5101";
    private static final String VARIANCE = "5002";
    private static final DateTimeFormatter PERIOD_FMT = DateTimeFormatter.ofPattern("yyyy-MM");

    private final FinanceService financeService;
    private final FinPeriodService periodService;
    private final FinVoucherMapper voucherMapper;

    @Override
    public VoucherRef postCollect(CollectVoucher voucher) {
        BigDecimal total = BigDecimal.ZERO;
        for (CollectLine line : voucher.lines()) {
            total = total.add(nz(line.amount()));
        }
        if (total.signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "归集单合计必须大于 0");
        }
        List<VoucherPostRequest.Line> lines = new ArrayList<>();
        VoucherPostRequest.Line debit = new VoucherPostRequest.Line();
        debit.setSubjectCode(OVERHEAD);
        debit.setDebitAmount(total);
        debit.setSummary("制造费用归集-" + voucher.docNo());
        lines.add(debit);
        for (CollectLine item : voucher.lines()) {
            if (nz(item.amount()).signum() <= 0) {
                // 0 金额分录会被 FinanceService.post 直接拒（坑 45），这里先跳过
                continue;
            }
            VoucherPostRequest.Line credit = new VoucherPostRequest.Line();
            credit.setSubjectCode(item.subjectCode());
            credit.setCreditAmount(nz(item.amount()));
            credit.setSummary(item.summary() == null ? "制造费用归集-" + voucher.docNo() : item.summary());
            lines.add(credit);
        }
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(BIZ_TYPE_COLLECT);
        req.setBizId(voucher.periodId());
        req.setBizNo(voucher.docNo());
        req.setVoucherDate(voucherDateOf(voucher.period()));
        req.setRemark("制造费用归集自动记账：" + voucher.docNo() + "（期间 " + voucher.period() + "）");
        req.setLines(lines);
        FinVoucher posted = financeService.post(req);
        return new VoucherRef(posted.getId(), posted.getDocNo());
    }

    @Override
    public VoucherRef postAllocation(AllocationVoucher voucher) {
        BigDecimal amount = nz(voucher.amount());
        if (amount.signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "分配金额必须大于 0");
        }
        List<VoucherPostRequest.Line> lines = new ArrayList<>();
        VoucherPostRequest.Line debit = new VoucherPostRequest.Line();
        debit.setSubjectCode(VARIANCE);
        debit.setDebitAmount(amount);
        debit.setSummary("制造费用分配-" + voucher.docNo());
        lines.add(debit);
        VoucherPostRequest.Line credit = new VoucherPostRequest.Line();
        credit.setSubjectCode(OVERHEAD);
        credit.setCreditAmount(amount);
        credit.setSummary("制造费用分配-" + voucher.docNo());
        lines.add(credit);

        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(BIZ_TYPE_ALLOC);
        req.setBizId(voucher.allocationId());
        req.setBizNo(voucher.docNo());
        req.setVoucherDate(voucher.voucherDate() == null ? LocalDate.now() : voucher.voucherDate());
        req.setRemark("制造费用分配自动记账：" + voucher.docNo() + "（期间 " + voucher.period() + "）");
        req.setLines(lines);
        FinVoucher posted = financeService.post(req);
        return new VoucherRef(posted.getId(), posted.getDocNo());
    }

    @Override
    public void voidVoucher(Long voucherId) {
        financeService.voidVoucher(voucherId);
    }

    @Override
    public BigDecimal periodDebitBalance(String subjectCode, String period) {
        BigDecimal value = voucherMapper.selectPeriodDebitBalance(subjectCode, period);
        return value == null ? BigDecimal.ZERO.setScale(4) : value;
    }

    @Override
    public boolean periodClosed(String period) {
        FinPeriod row = periodService.findByPeriod(period);
        return row != null && "CLOSED".equals(row.getStatus());
    }

    /** 期间最后一天，且不超过今天（给历史期间补归集时凭证不能落到未来/今天以外） */
    private static LocalDate voucherDateOf(String period) {
        LocalDate end = YearMonth.parse(period, PERIOD_FMT).atEndOfMonth();
        LocalDate today = LocalDate.now();
        return end.isAfter(today) ? today : end;
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }
}
