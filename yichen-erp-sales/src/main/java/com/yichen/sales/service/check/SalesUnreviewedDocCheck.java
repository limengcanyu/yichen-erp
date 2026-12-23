package com.yichen.sales.service.check;

import com.yichen.common.spi.PeriodCloseCheck;
import com.yichen.common.spi.PeriodCloseCheckResult;
import com.yichen.sales.mapper.SalesCloseCheckMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 本期未审核的销售单据（M58，WARN）。
 * <p>未审的销售出库意味着「货可能已经发了、收入这期没认」，关账的人必须知道。
 */
@Component
@RequiredArgsConstructor
public class SalesUnreviewedDocCheck implements PeriodCloseCheck {

    private final SalesCloseCheckMapper closeCheckMapper;

    @Override
    public String code() {
        return UNREVIEWED_DOC;
    }

    @Override
    public String name() {
        return "未审核业务单据";
    }

    @Override
    public String module() {
        return "sales";
    }

    @Override
    public Severity severity() {
        return Severity.WARN;
    }

    @Override
    public int order() {
        return 50;
    }

    @Override
    public PeriodCloseCheckResult check(String period, LocalDate from, LocalDate to) {
        List<PeriodCloseCheckResult.Item> items = closeCheckMapper.selectUnreviewed(from, to);
        if (items == null || items.isEmpty()) {
            return PeriodCloseCheckResult.pass("无");
        }
        return PeriodCloseCheckResult.fail("销售 " + items.size() + " 张单据未审核", items.size(),
                BigDecimal.ZERO, items);
    }
}
