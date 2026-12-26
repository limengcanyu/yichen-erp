package com.yichen.finance.service.check;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.spi.PeriodCloseCheck;
import com.yichen.common.spi.PeriodCloseCheckResult;
import com.yichen.finance.entity.FinPriceDiffAlloc;
import com.yichen.finance.mapper.FinPriceDiffAllocMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import com.yichen.finance.service.PriceDiffAllocService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 材料成本差异未分摊（M105，WARN，order 87）。
 *
 * <p>1404 是「发票额 ≠ 入库暂估额」的差异池（M104）。已销售那部分对应的价差本该随出库成本进 6401，
 * 留在 1404 就等于把已实现差异算成资产：资产端存货虚高（超支）/虚低（节约），利润端毛利同时偏离。
 * 期末没分摊就关账，这笔偏差会被「锁」进已关账期间。
 *
 * <p><b>通过条件</b>：截至期末 1404 余额为 0，<b>或</b>本期已有 APPLIED 分摊单。
 * 与 {@link ProductionVarianceUnclosedCheck} 的三点区别：
 * <ol>
 *   <li>口径是 {@code voucher_date <= 期末}（累计），不是本期发生额——差异是历史累积的（同 5002 的理由）；</li>
 *   <li>严重级 WARN 而不是 BLOCK：差异不分摊不破坏借贷平衡，只是毛利不准；而且没有销售的月份
 *       已消耗比恒为 0、本就无法分摊，BLOCK 会让用户关不了账；</li>
 *   <li>「本期有分摊单」即通过——哪怕分摊后仍有残额（在库部分的价差本来就该留在 1404）。</li>
 * </ol>
 */
@Component
@RequiredArgsConstructor
public class PriceDiffUnallocatedCheck implements PeriodCloseCheck {

    private static final BigDecimal EPS = new BigDecimal("0.01");
    private static final DateTimeFormatter PERIOD_FMT = DateTimeFormatter.ofPattern("yyyy-MM");

    private final FinVoucherMapper voucherMapper;
    private final FinPriceDiffAllocMapper allocMapper;

    @Override
    public String code() {
        return PRICE_DIFF_UNALLOCATED;
    }

    @Override
    public String name() {
        return "材料成本差异未分摊";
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
        return 87;
    }

    @Override
    public PeriodCloseCheckResult check(String period, LocalDate from, LocalDate to) {
        BigDecimal balance = voucherMapper.selectDebitBalanceUntil(PriceDiffAllocService.SUBJECT_PRICE_DIFF, to);
        if (balance == null || balance.abs().compareTo(EPS) < 0) {
            return PeriodCloseCheckResult.pass("无");
        }
        Long applied = allocMapper.selectCount(new LambdaQueryWrapper<FinPriceDiffAlloc>()
                .eq(FinPriceDiffAlloc::getPeriod, YearMonth.parse(period, PERIOD_FMT).format(PERIOD_FMT))
                .eq(FinPriceDiffAlloc::getStatus, FinPriceDiffAlloc.STATUS_APPLIED));
        if (applied != null && applied > 0) {
            return PeriodCloseCheckResult.pass("本期已分摊，1404 余额 "
                    + balance.stripTrailingZeros().toPlainString() + " 为在库部分价差");
        }
        return PeriodCloseCheckResult.fail(
                "截至 " + to + " 1404 材料成本差异余额 " + balance.stripTrailingZeros().toPlainString()
                        + " 本期未分摊（已销部分仍挂在存货里）",
                1, balance,
                List.of(PeriodCloseCheckResult.Item.of(PriceDiffAllocService.SUBJECT_PRICE_DIFF, balance,
                        "在「会计期间」页执行材料成本差异分摊")));
    }
}
