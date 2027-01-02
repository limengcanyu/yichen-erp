package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.VatFilingView;
import com.yichen.finance.dto.VatHistoryRow;
import com.yichen.finance.dto.VatRateRow;
import com.yichen.finance.entity.FinPeriod;
import com.yichen.finance.mapper.FinPeriodMapper;
import com.yichen.finance.mapper.VatFilingMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 增值税申报底稿（M147，设计见 {@code docs/vat-filing-design.md}）。
 *
 * <p>M144 把进项记进 {@code 2221-01}、M145 把销项记进 {@code 2221-02}、M146 让业务员能按价外报税，
 * 但系统里**没有任何出口回答「这个月该交多少税」**——只能自己去科目余额表翻两个子科目再心算。
 * 本服务把主表（销项 / 进项 / 留抵 / 应纳）、分税率附表、未拆税历史行一次算出来。</p>
 *
 * <p><b>口径要点（改动前务必看设计文档）：</b></p>
 * <ul>
 *   <li>D1 主表读凭证（账载），附表读单据行；两者差额 {@code docDiff} 并列展示，不抹平。</li>
 *   <li>D2 不依赖 {@code fin_period} 是否存在——真机 2027-01 有凭证却没有期间行，要求期间必须先建会让一开年取不到数。</li>
 *   <li>D3 销项净 = 贷 − 借、进项净 = 借 − 贷，允许负数（退货多于销售的期间）。</li>
 *   <li>D4 应纳 = 销项净 − 进项净 − 上期留抵；负数即期末留抵。</li>
 *   <li>D5 排除 {@code PERIOD_CLOSING}（在 SQL 里，见 {@link VatFilingMapper}）。</li>
 *   <li>D6 税率认行快照；{@code tax_rate IS NULL} 的历史行单列清单、税额恒 0。</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class VatFilingService {

    private static final String OUT_SUBJECT = "2221-02";  // 应交增值税-销项税额
    private static final String IN_SUBJECT = "2221-01";   // 应交增值税-进项税额
    private static final BigDecimal TOLERANCE = new BigDecimal("0.01"); // 坑 42：按界面显示精度

    private final VatFilingMapper vatMapper;
    private final FinPeriodMapper periodMapper;

    /** 申报底稿；{@code period} 为空时取当月 */
    public VatFilingView view(String period) {
        YearMonth ym = parsePeriod(period);
        LocalDate from = ym.atDay(1);
        LocalDate to = ym.atEndOfMonth();

        VatFilingView view = new VatFilingView();
        view.setPeriod(ym.toString());
        view.setPeriodStatus(periodStatus(ym.toString()));

        // 1 主表：账载
        BigDecimal outDebit = BigDecimal.ZERO;
        BigDecimal outCredit = BigDecimal.ZERO;
        BigDecimal inDebit = BigDecimal.ZERO;
        BigDecimal inCredit = BigDecimal.ZERO;
        for (VatFilingMapper.SubjectSum sum : vatMapper.selectVatLines(from, to)) {
            BigDecimal d = nz(sum.getDebit());
            BigDecimal c = nz(sum.getCredit());
            if (OUT_SUBJECT.equals(sum.getSubjectCode())) { outDebit = d; outCredit = c; }
            if (IN_SUBJECT.equals(sum.getSubjectCode())) { inDebit = d; inCredit = c; }
        }
        BigDecimal outputNet = outCredit.subtract(outDebit);
        BigDecimal inputNet = inDebit.subtract(inCredit);
        view.setOutputTax(outCredit);
        view.setOutputReverse(outDebit);
        view.setOutputNet(outputNet);
        view.setInputTax(inDebit);
        view.setInputReverse(inCredit);
        view.setInputNet(inputNet);

        // 2 留抵与应纳
        BigDecimal openingCredit = nz(vatMapper.selectOpeningVatBalance(from));
        BigDecimal payable = outputNet.subtract(inputNet).subtract(openingCredit);
        view.setOpeningCredit(openingCredit);
        view.setPayable(payable);
        view.setClosingCredit(payable.signum() < 0 ? payable.negate() : BigDecimal.ZERO);

        // 3 附表：分税率 + 未拆税历史行
        List<VatRateRow> rows = new ArrayList<>();
        List<VatHistoryRow> history = new ArrayList<>();
        BigDecimal docOutputTax = BigDecimal.ZERO;
        BigDecimal docInputTax = BigDecimal.ZERO;
        for (VatFilingMapper.DocRateSum sum : vatMapper.selectDocRateRows(from, to)) {
            boolean output = "OUTPUT".equals(sum.getDirection());
            if (sum.getTaxRate() == null) {
                // 未拆税历史行（M144/M145 之前）：不进任何税率档，单列清单
                VatHistoryRow h = new VatHistoryRow();
                h.setDirection(sum.getDirection());
                h.setDocType(sum.getDocType());
                h.setLineCount(toInt(sum.getLineCount()));
                h.setAmount(nz(sum.getAmount()));
                history.add(h);
                continue;
            }
            VatRateRow row = new VatRateRow();
            row.setDirection(sum.getDirection());
            row.setTaxRate(sum.getTaxRate());
            row.setLineCount(toInt(sum.getLineCount()));
            row.setNetAmount(nz(sum.getNetAmount()));
            row.setTaxAmount(nz(sum.getTaxAmount()));
            row.setAmount(nz(sum.getAmount()));
            rows.add(row);
            if (output) docOutputTax = docOutputTax.add(row.getTaxAmount());
            else docInputTax = docInputTax.add(row.getTaxAmount());
        }
        // 同一税率档可能有多个 docType（SD+SR），合并成一行：申报表按税率分行
        rows = mergeByRate(rows);
        history.sort(Comparator.comparing(VatHistoryRow::getDirection).thenComparing(VatHistoryRow::getDocType));
        view.setRows(rows);
        view.setHistoryRows(history);
        view.setHistoryAmount(history.stream().map(VatHistoryRow::getAmount)
                .reduce(BigDecimal.ZERO, BigDecimal::add));
        view.setHistoryCount(history.stream().mapToInt(VatHistoryRow::getLineCount).sum());

        // 4 账载 vs 单据差额（D1：不抹平，作为「有凭证没走单据」的诊断信号）
        BigDecimal diffOutput = outputNet.subtract(docOutputTax);
        BigDecimal diffInput = inputNet.subtract(docInputTax);
        view.setDocDiffOutput(diffOutput);
        view.setDocDiffInput(diffInput);
        view.setDocConsistent(diffOutput.abs().compareTo(TOLERANCE) < 0 && diffInput.abs().compareTo(TOLERANCE) < 0);
        return view;
    }

    /** 同一税率档的多条（销售出库 + 销售退货）合成一行，行数与金额相加 */
    private List<VatRateRow> mergeByRate(List<VatRateRow> raw) {
        List<VatRateRow> merged = new ArrayList<>();
        for (VatRateRow r : raw) {
            VatRateRow hit = merged.stream()
                    .filter(m -> m.getDirection().equals(r.getDirection())
                            && m.getTaxRate().compareTo(r.getTaxRate()) == 0)
                    .findFirst().orElse(null);
            if (hit == null) {
                merged.add(r);
            } else {
                hit.setLineCount(hit.getLineCount() + r.getLineCount());
                hit.setNetAmount(hit.getNetAmount().add(r.getNetAmount()));
                hit.setTaxAmount(hit.getTaxAmount().add(r.getTaxAmount()));
                hit.setAmount(hit.getAmount().add(r.getAmount()));
            }
        }
        merged.sort(Comparator.comparing(VatRateRow::getDirection).thenComparing(VatRateRow::getTaxRate));
        return merged;
    }

    private YearMonth parsePeriod(String period) {
        if (period == null || period.isBlank()) return YearMonth.now();
        try {
            return YearMonth.parse(period.trim());
        } catch (DateTimeParseException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "期间格式应为 yyyy-MM，例如 2027-01");
        }
    }

    /**
     * 期间状态：CLOSED / OPEN / NONE。
     *
     * <p>没有 {@code fin_period} 行时返回 {@code NONE} 而**不是报错**（D2）：真机 2027-01 有凭证但没有期间行，
     * 报表照样要能出数，只提示「无期间记录」。
     */
    private String periodStatus(String period) {
        FinPeriod row = periodMapper.selectOne(new LambdaQueryWrapper<FinPeriod>()
                .eq(FinPeriod::getPeriod, period).last("LIMIT 1"));
        return row == null ? "NONE" : (row.getStatus() == null ? "OPEN" : row.getStatus());
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static int toInt(Long v) {
        return v == null ? 0 : v.intValue();
    }
}
