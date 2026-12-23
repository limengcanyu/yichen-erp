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
 * 分录金额异常的已记账凭证（M58，BLOCK）。
 * <p>异常形态：某条分录借贷同时为正，或两边都为 0。{@code FinanceService.post} 会直接拒掉，
 * 这里纯粹是「数据被改过」的兜底。
 */
@Component
@RequiredArgsConstructor
public class VoucherLineAnomalyCheck implements PeriodCloseCheck {

    private final FinPeriodMapper periodMapper;

    @Override
    public String code() {
        return VOUCHER_LINE_ANOMALY;
    }

    @Override
    public String name() {
        return "分录金额异常";
    }

    @Override
    public String module() {
        return "finance";
    }

    @Override
    public Severity severity() {
        return Severity.BLOCK;
    }

    @Override
    public int order() {
        return 20;
    }

    @Override
    public PeriodCloseCheckResult check(String period, LocalDate from, LocalDate to) {
        List<String> docNos = periodMapper.selectLineAnomalyDocNos(period);
        if (docNos == null || docNos.isEmpty()) {
            return PeriodCloseCheckResult.pass("无");
        }
        List<PeriodCloseCheckResult.Item> items = docNos.stream()
                .map(no -> PeriodCloseCheckResult.Item.of(no, null, "存在借贷同时有数或两边都为 0 的分录"))
                .toList();
        return PeriodCloseCheckResult.fail("本期 " + docNos.size() + " 张凭证存在金额异常分录", docNos.size(),
                BigDecimal.ZERO, items);
    }
}
