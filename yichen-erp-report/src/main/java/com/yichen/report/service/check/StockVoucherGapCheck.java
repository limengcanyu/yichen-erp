package com.yichen.report.service.check;

import com.yichen.common.spi.PeriodCloseCheck;
import com.yichen.common.spi.PeriodCloseCheckResult;
import com.yichen.report.dto.VoucherGapResponse;
import com.yichen.report.dto.VoucherGapRow;
import com.yichen.report.service.VoucherGapService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 截至期末的存货缺口单据（M58 调 M57 的既有口径，WARN）。
 *
 * <p>只报 {@code VOIDED}（凭证冲掉了、库存没回滚）与 {@code MISSING}（库存动了、凭证没出）两档：
 * 它们是确凿错账。{@code UNKEYED}（两侧都没单号的族级汇总）故意不报——它天生带历史差异，
 * 每次都会红，噪音会训练人闭眼点放行（设计 Q2）。</p>
 *
 * <p>口径是「截至期末累计」而不是「本期发生」：缺口服务本身是 as-of 快照，
 * 改区间要重写对账逻辑，而关账这个场景真正要问的是「账上现在还有几张对不上的单」。</p>
 */
@Component
@RequiredArgsConstructor
public class StockVoucherGapCheck implements PeriodCloseCheck {

    /** asOf 口径要扫全量单据，给足上限（明细会截断，但分档计数是全量） */
    private static final int LIMIT = 1000;

    private final VoucherGapService voucherGapService;

    @Override
    public String code() {
        return STOCK_VOUCHER_GAP;
    }

    @Override
    public String name() {
        return "存货缺口单据";
    }

    @Override
    public String module() {
        return "report";
    }

    @Override
    public Severity severity() {
        return Severity.WARN;
    }

    @Override
    public int order() {
        return 80;
    }

    @Override
    public PeriodCloseCheckResult check(String period, LocalDate from, LocalDate to) {
        LocalDate asOf = to.minusDays(1);
        VoucherGapResponse gap = voucherGapService.reconcile(asOf, null, LIMIT);
        List<VoucherGapRow> bad = gap.getRows() == null ? List.of() : gap.getRows().stream()
                .filter(r -> VoucherGapService.VOIDED.equals(r.getStatus())
                        || VoucherGapService.MISSING.equals(r.getStatus()))
                .toList();
        if (bad.isEmpty()) {
            return PeriodCloseCheckResult.pass("无");
        }
        long voided = bad.stream().filter(r -> VoucherGapService.VOIDED.equals(r.getStatus())).count();
        long missing = bad.size() - voided;
        BigDecimal amount = bad.stream()
                .map(VoucherGapRow::getDiff)
                .filter(java.util.Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        List<PeriodCloseCheckResult.Item> items = bad.stream()
                .map(r -> PeriodCloseCheckResult.Item.of(
                        r.getBizNo() == null ? "（无单号）" : r.getBizNo(),
                        r.getDiff(),
                        ("VOIDED".equals(r.getStatus()) ? "凭证已作废 · 库存未回滚" : "缺凭证")
                                + " · " + (r.getFamilyName() == null ? r.getFamily() : r.getFamilyName())))
                .toList();
        return PeriodCloseCheckResult.fail(
                "截至期末有 " + bad.size() + " 张对不上的单据（作废 " + voided + " / 缺凭证 " + missing + "）",
                bad.size(), amount, items);
    }
}
