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
 * 本期出现未登记记账口径的库存流水类型（M58 调 M56 的既有口径，WARN）。
 * <p>新类型没登记就是「既不明确该记账、也不明确不该记账」，比金额差更危险：它会被静默算成应记未记。
 */
@Component
@RequiredArgsConstructor
public class UnknownTransTypeCheck implements PeriodCloseCheck {

    private final TransScopeService transScopeService;

    @Override
    public String code() {
        return UNKNOWN_TRANS_TYPE;
    }

    @Override
    public String name() {
        return "未登记的流水类型";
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
        return 70;
    }

    @Override
    public PeriodCloseCheckResult check(String period, LocalDate from, LocalDate to) {
        TransScopeResponse scope = transScopeService.scope(from, to.minusDays(1), null);
        List<String> unknown = scope.getUnknownTypes() == null ? List.of() : scope.getUnknownTypes();
        if (unknown.isEmpty()) {
            return PeriodCloseCheckResult.pass("无");
        }
        List<PeriodCloseCheckResult.Item> items = scope.getRows() == null ? List.of()
                : scope.getRows().stream()
                .filter(r -> !r.isRegistered())
                .map(r -> PeriodCloseCheckResult.Item.of(r.getTransType(), r.getAmount(), "未登记记账口径"))
                .toList();
        return PeriodCloseCheckResult.fail("本期出现 " + unknown.size() + " 个未登记的流水类型："
                + String.join("、", unknown), unknown.size(), BigDecimal.ZERO, items);
    }
}
