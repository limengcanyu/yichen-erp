package com.yichen.inventory.service.check;

import com.yichen.common.spi.PeriodCloseCheck;
import com.yichen.common.spi.PeriodCloseCheckResult;
import com.yichen.inventory.mapper.InventoryCloseCheckMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 本期未审核的库存单据（M58，WARN）。
 * <p>未审盘点单意味着「账实差异可能还没调」；未审调拨/状态转移不影响总账（M56 归中性），
 * 但仍是没走完的单据，一并报出来。
 */
@Component
@RequiredArgsConstructor
public class InventoryUnreviewedDocCheck implements PeriodCloseCheck {

    private final InventoryCloseCheckMapper closeCheckMapper;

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
        return "inventory";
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
        return PeriodCloseCheckResult.fail("库存 " + items.size() + " 张单据未审核", items.size(),
                BigDecimal.ZERO, items);
    }
}
