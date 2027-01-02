package com.yichen.finance.service.check;

import com.yichen.common.spi.PeriodCloseCheck;
import com.yichen.common.spi.PeriodCloseCheckResult;
import com.yichen.finance.entity.FinVatTransfer;
import com.yichen.finance.service.VatFilingService;
import com.yichen.finance.service.VatTransferService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;

/**
 * 本期有应纳或留抵增值税、但没按当前底稿做月末结转（M149，WARN）。
 *
 * <p>为什么不 BLOCK：结转是月末动作，财务完全可能关账后再补做；而且关账本身不改变
 * {@code 2221-01/02} 的年度累计口径，硬拦只会把当月关账卡在一个「记账顺序」上。
 *
 * <p>判据是「<b>结转金额对不对</b>」而不是「有没有单」：结转之后又补记了销项（新增出库 / 退货），
 * 底稿的应纳变了、结转单记的还是旧数，同样要重转——与
 * {@link SurchargeNotProvisionedCheck}、M142 的坏账检查同一思路。
 *
 * <p>容差 0.01：按界面显示精度取（AGENTS 坑 42）。
 */
@Component
@RequiredArgsConstructor
public class VatNotTransferredCheck implements PeriodCloseCheck {

    private static final BigDecimal TOLERANCE = new BigDecimal("0.01");

    private final VatTransferService transferService;
    private final VatFilingService vatFilingService;

    @Override
    public String code() {
        return VAT_NOT_TRANSFERRED;
    }

    @Override
    public String name() {
        return "增值税未结转";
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
        return 90;
    }

    @Override
    public PeriodCloseCheckResult check(String period, LocalDate from, LocalDate to) {
        BigDecimal payable = nz(vatFilingService.view(period).getPayable()).setScale(2, RoundingMode.HALF_UP);
        FinVatTransfer active = transferService.findActive(period);

        if (payable.signum() == 0 && active == null) {
            return PeriodCloseCheckResult.pass("本期销项与进项持平，无需结转");
        }
        if (active == null) {
            String what = payable.signum() > 0
                    ? "应纳增值税 " + payable.toPlainString()
                    : "留抵 " + payable.abs().toPlainString();
            return PeriodCloseCheckResult.fail(
                    "本期" + what + "，未做增值税月末结转（2221-01/02 → 2221-06 未交增值税）："
                            + "不结转则资产负债表应交税费仍是累计口径，缴税时没有科目承接",
                    1, payable.abs(),
                    List.of(PeriodCloseCheckResult.Item.of(period, payable.abs(),
                            "到「税款缴纳」页面按期间 " + period + " 做月末结转")));
        }

        BigDecimal stored = nz(active.getPayable()).setScale(2, RoundingMode.HALF_UP);
        BigDecimal gap = stored.subtract(payable);
        if (gap.abs().compareTo(TOLERANCE) <= 0) {
            return PeriodCloseCheckResult.pass("已结转（" + active.getDocNo() + "，应纳 " + stored.toPlainString() + "）");
        }
        return PeriodCloseCheckResult.fail(
                "已结转单 " + active.getDocNo() + " 记的应纳 " + stored.toPlainString()
                        + " 与当前底稿 " + payable.toPlainString() + " 不一致（差 " + gap.toPlainString()
                        + "）：请作废后按当前底稿重新结转",
                1, gap.abs(),
                List.of(PeriodCloseCheckResult.Item.of(period, gap.abs(),
                        "作废 " + active.getDocNo() + " 后重新结转")));
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }
}
