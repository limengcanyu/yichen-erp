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
 * 借贷不平衡的已记账凭证（M58，BLOCK）。
 * <p>正常写入被 {@code FinanceService.post} 拦住了，能出现只说明数据被直接改库/迁移写坏 ——
 * 放行它等于承认「账错了也能关」。
 */
@Component
@RequiredArgsConstructor
public class UnbalancedVoucherCheck implements PeriodCloseCheck {

    private final FinPeriodMapper periodMapper;

    @Override
    public String code() {
        return VOUCHER_UNBALANCED;
    }

    @Override
    public String name() {
        return "借贷不平衡凭证";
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
        return 10;
    }

    @Override
    public PeriodCloseCheckResult check(String period, LocalDate from, LocalDate to) {
        List<String> docNos = periodMapper.selectUnbalancedDocNos(period);
        if (docNos == null || docNos.isEmpty()) {
            return PeriodCloseCheckResult.pass("无");
        }
        List<PeriodCloseCheckResult.Item> items = docNos.stream()
                .map(no -> PeriodCloseCheckResult.Item.of(no, null, "借方合计 ≠ 贷方合计"))
                .toList();
        return PeriodCloseCheckResult.fail("本期 " + docNos.size() + " 张凭证借贷不平", docNos.size(),
                BigDecimal.ZERO, items);
    }
}
