package com.yichen.finance.service.check;

import com.yichen.common.spi.PeriodCloseCheck;
import com.yichen.common.spi.PeriodCloseCheckResult;
import com.yichen.finance.entity.FinSurchargeProvision;
import com.yichen.finance.service.SurchargeProvisionService;
import com.yichen.finance.service.VatFilingService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;

/**
 * 本期应纳增值税为正、但附加税费没按当前基数计提（M148，WARN）。
 *
 * <p>为什么 WARN 不是 BLOCK：小微企业常有「本期免缴附加」的地方性口径，也可能财务决定并入下期，
 * 硬拦会逼用户造一张金额为 0 的单据；给已有流程加硬拦等于给过去所有关账用例加前置条件（与 M73/M142 同款理由）。
 *
 * <p>判据是「<b>基数对不对</b>」而不是「有没有单」：已计提但应纳额在那之后变了（期间内补录出库 / 退货），
 * 基数与当期应纳不一致同样提示重提。留抵月份（应纳 ≤ 0）直接 PASS——没有税基就没有附加税。
 *
 * <p>容差 0.01：按界面显示精度取，不按字段精度（AGENTS 坑 42）。
 */
@Component
@RequiredArgsConstructor
public class SurchargeNotProvisionedCheck implements PeriodCloseCheck {

    private static final BigDecimal TOLERANCE = new BigDecimal("0.01");

    private final SurchargeProvisionService surchargeService;
    private final VatFilingService vatFilingService;

    @Override
    public String code() {
        return SURCHARGE_NOT_PROVISIONED;
    }

    @Override
    public String name() {
        return "附加税费未计提";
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
        return 89;
    }

    @Override
    public PeriodCloseCheckResult check(String period, LocalDate from, LocalDate to) {
        BigDecimal payable = nz(vatFilingService.view(period).getPayable()).setScale(2, RoundingMode.HALF_UP);
        FinSurchargeProvision active = surchargeService.findActive(period);

        if (payable.signum() <= 0) {
            return PeriodCloseCheckResult.pass(payable.signum() < 0
                    ? "本期增值税为留抵 " + payable.abs().toPlainString() + "，无应纳额，不涉及附加税费"
                    : "本期无应纳增值税，不涉及附加税费");
        }
        if (active == null) {
            BigDecimal estimate = payable.multiply(new BigDecimal("0.12")).setScale(2, RoundingMode.HALF_UP);
            return PeriodCloseCheckResult.fail(
                    "本期应纳增值税 " + payable.toPlainString() + "，未计提附加税费"
                            + "（城建税 / 教育费附加 / 地方教育附加，按 7%/3%/2% 约 " + estimate.toPlainString()
                            + "）：如确认无需计提可填原因放行",
                    1, estimate,
                    List.of(PeriodCloseCheckResult.Item.of(period, estimate,
                            "到「附加税费计提」页面按期间 " + period + " 计提")));
        }

        BigDecimal base = nz(active.getBaseAmount()).setScale(2, RoundingMode.HALF_UP);
        BigDecimal gap = base.subtract(payable);
        if (gap.abs().compareTo(TOLERANCE) <= 0) {
            return PeriodCloseCheckResult.pass("已计提（" + active.getDocNo() + "，基数 " + base.toPlainString() + "）");
        }
        return PeriodCloseCheckResult.fail(
                "已计提单 " + active.getDocNo() + " 的基数 " + base.toPlainString()
                        + " 与当前应纳增值税 " + payable.toPlainString() + " 不一致（差 " + gap.toPlainString()
                        + "）：请作废后按当前应纳额重新计提",
                1, gap.abs(),
                List.of(PeriodCloseCheckResult.Item.of(period, gap.abs(),
                        "作废 " + active.getDocNo() + " 后重新计提")));
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }
}
