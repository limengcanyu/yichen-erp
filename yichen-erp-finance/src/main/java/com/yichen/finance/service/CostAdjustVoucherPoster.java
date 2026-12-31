package com.yichen.finance.service;

import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.CostAdjustVoucherPort;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinPeriod;
import com.yichen.finance.mapper.FinVoucherMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 成本重估单自动记账（M21-C-1，见 {@code docs/cost-variance-voucher-design.md}）。
 *
 * <p>存货与销售成本按各自差额调方向，对方科目统一是 5002 生产成本差异
 * （M41 起 5001 正名为「生产成本」用于在制品归集，差异挪到 5002，见 docs/production-cost-voucher-design.md）：
 * <ul>
 *   <li>在手差额 &gt; 0 → 借 1405 库存商品；&lt; 0 → 贷 1405；</li>
 *   <li>已实现差额 &gt; 0 → 借 6401 主营业务成本；&lt; 0 → 贷 6401；</li>
 *   <li>5002 生产成本差异 记反向净额（成本超支在借方、节约在贷方）。</li>
 * </ul>
 *
 * <p>幂等由 {@link FinanceService#post} 的 {@code biz_type + biz_id} 唯一保证：
 * MES 重复重估、人工重复点都不会多记一张凭证。
 */
@Service
@RequiredArgsConstructor
public class CostAdjustVoucherPoster implements CostAdjustVoucherPort {

    static final String BIZ_TYPE = "COST_ADJUST";
    private static final String STOCK = "1405";
    private static final String COGS = "6401";
    private static final String VARIANCE = "5002";

    private final FinanceService financeService;
    private final FinPeriodService periodService;
    private final FinVoucherMapper voucherMapper;

    /**
     * M87 差异结转取 5002 累计余额（借方为正）。
     * <p>必须走「截至某日」累计口径而非本期发生额：5002 的残额是历史累积的（设计 D17）。
     */
    @Override
    public BigDecimal debitBalanceUntil(String subjectCode, LocalDate toDate) {
        if (subjectCode == null || toDate == null) {
            return null;
        }
        return voucherMapper.selectDebitBalanceUntil(subjectCode, toDate);
    }

    /**
     * M127 差异结转口径闸门：拆 5002 余额要用「某业务类型的借/贷发生额」。
     *
     * <p>口径与 {@link #debitBalanceUntil} 同源（都带 {@code l.deleted = FALSE}），
     * 否则「几段之和 == 余额」这条恒等式会因为一条被逻辑删除的分录而破。
     */
    @Override
    public SubjectAmount subjectAmountUntil(String subjectCode, String bizType, LocalDate toDate) {
        if (subjectCode == null || bizType == null || toDate == null) {
            return null;
        }
        FinVoucherMapper.AmountRow row = voucherMapper.selectSubjectAmountUntil(subjectCode, bizType, toDate);
        if (row == null) {
            return new SubjectAmount(BigDecimal.ZERO, BigDecimal.ZERO);
        }
        return new SubjectAmount(
                row.getDebit() == null ? BigDecimal.ZERO : row.getDebit(),
                row.getCredit() == null ? BigDecimal.ZERO : row.getCredit());
    }

    /** M87 守卫：已关账期间不允许再摊差异（重估会往已结的期间塞凭证） */    @Override
    public boolean periodClosed(String period) {
        FinPeriod row = periodService.findByPeriod(period);
        return row != null && "CLOSED".equals(row.getStatus());
    }

    /**
     * M129 重估两侧对照：按凭证单号取 5002 净额（贷 − 借）。
     * <p>口径与 {@link #subjectAmountUntil} 同源，保证「逐单净额之和 == 总额」。
     */
    @Override
    public java.util.Map<String, BigDecimal> subjectNetByBizNo(String subjectCode, String bizType,
                                                               LocalDate toDate) {
        if (subjectCode == null || bizType == null || toDate == null) {
            return java.util.Map.of();
        }
        java.util.Map<String, BigDecimal> map = new java.util.LinkedHashMap<>();
        for (FinVoucherMapper.BizNoNetRow row : voucherMapper.selectSubjectNetByBizNo(subjectCode, bizType, toDate)) {
            if (row.getBizNo() != null) {
                map.put(row.getBizNo(), row.getNet() == null ? BigDecimal.ZERO : row.getNet());
            }
        }
        return map;
    }

    /** M129：某业务类型下已有凭证的单号（不限科目），用来区分「缺凭证」与「记到别的科目」 */
    @Override
    public java.util.Set<String> bizNosWithVoucher(String bizType, LocalDate toDate) {
        if (bizType == null || toDate == null) {
            return java.util.Set.of();
        }
        return new java.util.LinkedHashSet<>(voucherMapper.selectBizNosWithVoucher(bizType, toDate));
    }

    /**
     * M129 对方科目订正：{@code 借 5002 / 贷 5001}。
     *
     * <p>只用于「单应记 −7.40、凭证写成借 5001」这类历史旧口径错。原凭证保留不动。
     * 幂等靠 {@code biz_id = -adjustId}（正单用正 id，订正用负 id，不会撞 {@code uk_fin_voucher_biz}）。
     */
    @Override
    public void postCounterSubjectFix(Long adjustId, String docNo, BigDecimal amount, LocalDate voucherDate) {
        BigDecimal amt = nz(amount);
        if (adjustId == null || docNo == null || amt.signum() == 0) {
            return;
        }
        BigDecimal abs = amt.abs();
        String summary = "成本重估对方科目订正-" + docNo;
        List<VoucherPostRequest.Line> lines = new ArrayList<>();
        // 单应记为负（成本下调）→ 该借 5002；为正（上调）→ 该贷 5002、借 5001
        VoucherPostRequest.Line variance = new VoucherPostRequest.Line();
        variance.setSubjectCode(VARIANCE);
        variance.setSummary(summary);
        VoucherPostRequest.Line production = new VoucherPostRequest.Line();
        production.setSubjectCode("5001");
        production.setSummary(summary);
        if (amt.signum() < 0) {
            variance.setDebitAmount(abs);
            production.setCreditAmount(abs);
        } else {
            variance.setCreditAmount(abs);
            production.setDebitAmount(abs);
        }
        lines.add(variance);
        lines.add(production);

        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(BIZ_TYPE);
        req.setBizId(-adjustId);
        req.setBizNo(docNo + "-FIX");
        req.setVoucherDate(voucherDate);
        req.setRemark("M129 重估对方科目订正：原凭证把 5002 记到 5001（" + docNo + "，"
                + amt.stripTrailingZeros().toPlainString() + "）");
        req.setLines(lines);
        financeService.post(req);
    }

    @Override
    public void postCostAdjust(CostAdjustVoucher voucher) {
        BigDecimal stockDiff = nz(voucher.stockDiff());
        BigDecimal realizedDiff = nz(voucher.realizedDiff());
        if (stockDiff.signum() == 0 && realizedDiff.signum() == 0) {
            // 差额为 0 没有金额可记：SKIPPED 单与「刚好一致」的调整单都不该留空白凭证
            return;
        }
        String summary = "成本重估-" + voucher.docNo();
        List<VoucherPostRequest.Line> lines = new ArrayList<>();
        addDiffLine(lines, STOCK, summary, stockDiff);
        addDiffLine(lines, COGS, summary, realizedDiff);

        BigDecimal net = stockDiff.add(realizedDiff);
        if (net.signum() != 0) {
            VoucherPostRequest.Line variance = new VoucherPostRequest.Line();
            variance.setSubjectCode(VARIANCE);
            variance.setSummary(summary);
            if (net.signum() > 0) {
                variance.setCreditAmount(net);
            } else {
                variance.setDebitAmount(net.negate());
            }
            lines.add(variance);
        }

        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(BIZ_TYPE);
        req.setBizId(voucher.adjustId());
        req.setBizNo(voucher.docNo());
        req.setVoucherDate(voucher.voucherDate());
        req.setRemark("成本重估自动记账：" + voucher.docNo()
                + (voucher.workOrderNo() == null ? "" : "（工单 " + voucher.workOrderNo() + "）"));
        req.setLines(lines);
        try {
            financeService.post(req);
        } catch (BusinessException e) {
            // 原凭证所在期间已关账：差异不能回写历史月份，也不自动改到当期（口径静默变化比报错可怕）
            if (e.getCode() == ErrorCode.PERIOD_CLOSED.getCode()) {
                throw new BusinessException(ErrorCode.PERIOD_CLOSED,
                        "原凭证期间 " + FinPeriodService.periodOf(voucher.voucherDate())
                                + " 已关账，成本重估差异不能回写该期间；差异请走当期成本调整");
            }
            throw e;
        }
    }

    /** 差额为正记借方、为负记贷方；为 0 不出分录 */
    private static void addDiffLine(List<VoucherPostRequest.Line> lines, String subject,
                                    String summary, BigDecimal diff) {
        if (diff.signum() == 0) {
            return;
        }
        VoucherPostRequest.Line line = new VoucherPostRequest.Line();
        line.setSubjectCode(subject);
        line.setSummary(summary);
        if (diff.signum() > 0) {
            line.setDebitAmount(diff);
        } else {
            line.setCreditAmount(diff.negate());
        }
        lines.add(line);
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }
}
