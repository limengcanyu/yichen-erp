package com.yichen.finance.service.check;

import com.yichen.common.spi.PeriodCloseCheck;
import com.yichen.common.spi.PeriodCloseCheckResult;
import com.yichen.finance.entity.FinBadDebtProvision;
import com.yichen.finance.service.BadDebtProvisionService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;

/**
 * 本期期末有未结应收，但 1231 坏账准备余额与「按期末账龄重算的目标准备」不一致，且本期无有效计提单（M142，WARN）。
 *
 * <p>为什么是 WARN 不是 BLOCK：比例由财务判断，可能存在「本期确认无需调整」的月份，硬拦会逼用户造一张
 * 差额为 0 的单据；而且给已有流程加硬拦等于给过去所有关账用例加前置条件（与 M73 同款理由）。
 *
 * <p>判据用<b>余额 vs 目标</b>而不是「有没有单据」：有单据但期末账龄已变（期间内补录了历史应收、或有作废）
 * 时余额照样不对，这时该提示「重新计提」而不是放过。与 {@code IMPAIRMENT_NOT_PROVISIONED} 分工：
 * 那一项管存货跌价（1471），这一项管应收（1231）。
 *
 * <p>容差 0.01：按界面显示精度取，不按字段精度（AGENTS 坑 42）。
 */
@Component
@RequiredArgsConstructor
public class BadDebtNotProvisionedCheck implements PeriodCloseCheck {

    private static final BigDecimal TOLERANCE = new BigDecimal("0.01");

    private final BadDebtProvisionService badDebtService;

    @Override
    public String code() {
        return BAD_DEBT_NOT_PROVISIONED;
    }

    @Override
    public String name() {
        return "坏账准备未计提";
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
        return 88;
    }

    @Override
    public PeriodCloseCheckResult check(String period, LocalDate from, LocalDate to) {
        // to 是下月首日（不含）→ 期末日 = to − 1 天
        LocalDate asOf = to.minusDays(1);
        BigDecimal outstanding = badDebtService.outstandingAt(asOf).setScale(2, RoundingMode.HALF_UP);
        BigDecimal balance = badDebtService.provisionBalanceAt(asOf).setScale(2, RoundingMode.HALF_UP);

        if (outstanding.signum() == 0 && balance.signum() == 0) {
            return PeriodCloseCheckResult.pass("期末无未结应收");
        }

        BigDecimal target = badDebtService.targetAmountAt(asOf);
        BigDecimal gap = balance.subtract(target).setScale(2, RoundingMode.HALF_UP);
        FinBadDebtProvision active = badDebtService.findActive(period);

        if (gap.abs().compareTo(TOLERANCE) <= 0) {
            return PeriodCloseCheckResult.pass(active == null
                    ? "坏账准备余额与目标一致（" + target.toPlainString() + "）"
                    : "已计提（" + active.getDocNo() + "）");
        }

        String why = active == null
                ? "本期未计提"
                : "已有计提单 " + active.getDocNo() + "，但期末账龄已变化";
        return PeriodCloseCheckResult.fail(
                "期末未结应收 " + outstanding.toPlainString() + "，坏账准备应 "
                        + target.toPlainString() + "、实际 " + balance.toPlainString()
                        + "（差额 " + gap.toPlainString() + "）：" + why + "（如确认无需调整可填原因放行）",
                1, gap.abs(),
                List.of(PeriodCloseCheckResult.Item.of(period, gap.abs(),
                        "到「坏账准备」页面按期末日期" + (active == null ? "生成" : "重新生成") + "计提单")));
    }
}
