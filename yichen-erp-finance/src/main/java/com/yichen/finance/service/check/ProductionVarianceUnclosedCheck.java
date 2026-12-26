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
 * 生产成本差异未结转（M87，WARN，order 86）。
 *
 * <p>5002 是「完工工费贷记 / 制造费用分配借记」的差异池，期末应被差异结转摊平（逐批重估）到 0。
 * 留着余额意味着：这笔成本差异还挂在资负表的「存货」行里（5002 在存货行内是减项），
 * 在库部分本该进 1405、已销部分本该进 6401。不结会让存货与毛利同时偏离实际。
 *
 * <p>与 M76 月结报表里的 {@code VARIANCE_UNSETTLED}（INFO）分工不同：报表是「事后看见」，
 * 本检查是关账前「事前拦一下」，与 {@link OverheadUnallocatedCheck} 同范式。
 *
 * <p><b>必须用累计口径</b>（{@code voucher_date <= 期末}）而不是本期发生额：差异是历史累积的，
 * 本期没有新业务、残额仍在的情况用本期口径查不出来（设计 D12）。
 */
@Component
@RequiredArgsConstructor
public class ProductionVarianceUnclosedCheck implements PeriodCloseCheck {

    private static final String SUBJECT_VARIANCE = "5002";
    private static final BigDecimal EPS = new BigDecimal("0.01");

    private final FinVoucherMapper voucherMapper;

    @Override
    public String code() {
        return PROD_VARIANCE_UNCLOSED;
    }

    @Override
    public String name() {
        return "生产成本差异未结转";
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
        return 86;
    }

    @Override
    public PeriodCloseCheckResult check(String period, LocalDate from, LocalDate to) {
        BigDecimal balance = voucherMapper.selectDebitBalanceUntil(SUBJECT_VARIANCE, to);
        if (balance == null || balance.abs().compareTo(EPS) < 0) {
            return PeriodCloseCheckResult.pass("无");
        }
        return PeriodCloseCheckResult.fail(
                "截至 " + to + " 5002 生产成本差异累计余额 "
                        + balance.stripTrailingZeros().toPlainString() + " 未结转",
                1, balance,
                List.of(PeriodCloseCheckResult.Item.of(SUBJECT_VARIANCE, balance,
                        "差异未摊回完工入库批次（在库进 1405、已销进 6401），"
                                + "会一直挂在资负表存货行里")));
    }
}
