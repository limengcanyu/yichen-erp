package com.yichen.report.service.check;

import com.yichen.common.spi.PeriodCloseCheck;
import com.yichen.common.spi.PeriodCloseCheckResult;
import com.yichen.report.dto.TransScopeResponse;
import com.yichen.report.service.TransScopeService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 本期「应记未记」的库存流水（M58 调 M56 的既有口径，WARN）。
 * <p>正常情况下应为 0：采购入/退、销售出/退、成本重估、生产领退料、盘点、库存修正都已记账。
 * 不为 0 通常意味着出现了没登记记账口径的新类型 —— 不拦关账，但要人看一眼。
 */
@Component
@RequiredArgsConstructor
public class UnbookedStockCheck implements PeriodCloseCheck {

    private static final BigDecimal TOLERANCE = new BigDecimal("0.01");

    private final TransScopeService transScopeService;

    @Override
    public String code() {
        return UNBOOKED_STOCK;
    }

    @Override
    public String name() {
        return "库存应记未记";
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
        return 60;
    }

    @Override
    public PeriodCloseCheckResult check(String period, LocalDate from, LocalDate to) {
        // scope 的 to 是含当天的入参，这里传「下月1日 − 1 天」= 月末
        TransScopeResponse scope = transScopeService.scope(from, to.minusDays(1), null);
        BigDecimal amount = scope.getUnbookedAmount() == null ? BigDecimal.ZERO : scope.getUnbookedAmount();
        if (amount.abs().compareTo(TOLERANCE) < 0) {
            return PeriodCloseCheckResult.pass("无");
        }
        List<PeriodCloseCheckResult.Item> items = scope.getRows() == null ? List.of()
                : scope.getRows().stream()
                .filter(r -> "UNBOOKED".equals(r.getScope()))
                .map(r -> PeriodCloseCheckResult.Item.of(
                        r.getTransType(),
                        r.getAmount(),
                        (r.getTransTypeName() == null ? r.getTransType() : r.getTransTypeName())
                                + (r.isRegistered() ? "" : " · 未登记记账口径")))
                .toList();
        return PeriodCloseCheckResult.fail(
                "本期有 ¥" + amount.abs().toPlainString() + " 的库存变动应记未记", items.size(), amount, items);
    }
}
