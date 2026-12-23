package com.yichen.finance.service.check;

import com.yichen.common.spi.PeriodCloseCheck;
import com.yichen.common.spi.PeriodCloseCheckResult;
import com.yichen.finance.mapper.FinPeriodMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 本期草稿凭证（M58，WARN）。
 * <p>草稿 = 业务已经发生、账上还没有这笔。真实企业月底常有，所以是「填原因可放行」，不是硬拦。
 */
@Component
@RequiredArgsConstructor
public class DraftVoucherCheck implements PeriodCloseCheck {

    private final FinPeriodMapper periodMapper;

    @Override
    public String code() {
        return DRAFT_VOUCHER;
    }

    @Override
    public String name() {
        return "未过账（草稿）凭证";
    }

    @Override
    public String module() {
        return "finance";
    }

    @Override
    public Severity severity() {
        return Severity.WARN;
    }

    @Override
    public int order() {
        return 40;
    }

    @Override
    public PeriodCloseCheckResult check(String period, LocalDate from, LocalDate to) {
        List<String> docNos = periodMapper.selectDraftVoucherDocNos(period);
        if (docNos == null || docNos.isEmpty()) {
            return PeriodCloseCheckResult.pass("无");
        }
        List<PeriodCloseCheckResult.Item> items = docNos.stream()
                .map(no -> PeriodCloseCheckResult.Item.of(no, null, "草稿凭证 · 未过账"))
                .toList();
        return PeriodCloseCheckResult.fail("本期 " + docNos.size() + " 张草稿凭证未过账", docNos.size(),
                BigDecimal.ZERO, items);
    }
}
