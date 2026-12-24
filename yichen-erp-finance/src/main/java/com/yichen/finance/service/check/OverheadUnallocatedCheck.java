package com.yichen.finance.service.check;

import com.yichen.common.spi.PeriodCloseCheck;
import com.yichen.common.spi.PeriodCloseCheckResult;
import com.yichen.finance.mapper.FinVoucherMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 本期制造费用未分配 / 未结转（M59-B，WARN）。
 *
 * <p>5101 是「已发生、待分配」的费用池：归集借方、分配贷方，期末应为 0。留着余额有两种可能——
 * 没做归集/分配，或分了但没覆盖全部费用。两种情况都会让「制造费用没进产品成本」，
 * 毛利被高估，所以在关账前摆出来（WARN 可填原因放行：确实有不分配的费用也允许，但要留痕）。
 */
@Component
@RequiredArgsConstructor
public class OverheadUnallocatedCheck implements PeriodCloseCheck {

    private static final String SUBJECT_OVERHEAD = "5101";

    private final FinVoucherMapper voucherMapper;

    @Override
    public String code() {
        return OVERHEAD_UNALLOCATED;
    }

    @Override
    public String name() {
        return "制造费用未分配";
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
        return 85;
    }

    @Override
    public PeriodCloseCheckResult check(String period, LocalDate from, LocalDate to) {
        BigDecimal balance = voucherMapper.selectPeriodDebitBalance(SUBJECT_OVERHEAD, period);
        if (balance == null || balance.abs().compareTo(new BigDecimal("0.01")) < 0) {
            return PeriodCloseCheckResult.pass("无");
        }
        return PeriodCloseCheckResult.fail(
                "本期 5101 制造费用余额 " + balance.stripTrailingZeros().toPlainString() + " 未分配",
                1, balance,
                List.of(PeriodCloseCheckResult.Item.of(SUBJECT_OVERHEAD, balance,
                        "制造费用未结转进产品成本（借 5002 / 贷 5101）")));
    }
}
