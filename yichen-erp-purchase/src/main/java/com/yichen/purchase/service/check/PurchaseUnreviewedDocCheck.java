package com.yichen.purchase.service.check;

import com.yichen.common.spi.PeriodCloseCheck;
import com.yichen.common.spi.PeriodCloseCheckResult;
import com.yichen.purchase.mapper.PurchaseCloseCheckMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 本期未审核的采购单据（M58，WARN）。
 * <p>月底最后一张 PO 还在审批是常态，所以不拦关账；但它意味着「这批货的账这期没进」，
 * 关账的人必须知道并签字放行。
 */
@Component
@RequiredArgsConstructor
public class PurchaseUnreviewedDocCheck implements PeriodCloseCheck {

    private final PurchaseCloseCheckMapper closeCheckMapper;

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
        return "purchase";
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
        return PeriodCloseCheckResult.fail("采购 " + items.size() + " 张单据未审核", items.size(),
                BigDecimal.ZERO, items);
    }
}
