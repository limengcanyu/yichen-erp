package com.yichen.finance.service.check;

import com.yichen.common.spi.PeriodCloseCheck;
import com.yichen.common.spi.PeriodCloseCheckResult;
import com.yichen.finance.entity.FinIncomeTax;
import com.yichen.finance.service.IncomeTaxService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;

/**
 * 季末月：本年累计应纳税额还没预缴足（M150，WARN）。
 *
 * <p>为什么 <b>只在季末月判</b>：企业所得税是<b>按季预缴</b>，1、2、4、5、7、8、10、11 月本来就不该有
 * 预缴单，每月都判会让这 8 个月永远挂一条 WARN，用户只能无视它——检查项一旦常态红就等于没有。
 * 非季末月直接 {@code pass("非季度末，本项不适用")}。
 *
 * <p>为什么 WARN 不是 BLOCK：小微常有「本季免缴 / 缓缴」的地方口径，也可能财务决定季度结束后手工处理；
 * 硬拦会给过去所有关账用例加前置条件（与 M73/M142/M148/M149 同款理由）。
 *
 * <p>判据是「<b>应纳额对不对</b>」而不是「有没有单」：已有预缴单但此后利润表又变了（季末补记出库 / 退货），
 * 年累计应纳与单里记的不一致同样提示重提——与 {@link VatNotTransferredCheck} 同一思路。
 *
 * <p>容差 0.01：按界面显示精度取，不按字段精度（AGENTS 坑 42）。
 */
@Component
@RequiredArgsConstructor
public class IncomeTaxNotProvisionedCheck implements PeriodCloseCheck {

    private static final BigDecimal TOLERANCE = new BigDecimal("0.01");

    private final IncomeTaxService incomeTaxService;

    @Override
    public String code() {
        return INCOME_TAX_NOT_PROVISIONED;
    }

    @Override
    public String name() {
        return "企业所得税未预缴";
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
        return 91;
    }

    @Override
    public PeriodCloseCheckResult check(String period, LocalDate from, LocalDate to) {
        YearMonth ym = YearMonth.parse(period);
        if (ym.getMonthValue() % 3 != 0) {
            return PeriodCloseCheckResult.pass("非季度末（企业所得税按季预缴），本项不适用");
        }

        // 基数直接取利润表本年累计，与计提同源（D1：两处各算一次必然分叉）
        BigDecimal profit = incomeTaxService.yearProfit(to);
        BigDecimal taxable = profit.signum() > 0 ? profit : BigDecimal.ZERO;
        String quarter = ym.getYear() + "Q" + (ym.getMonthValue() / 3);

        FinIncomeTax active = incomeTaxService.findActive(quarter);
        BigDecimal rate = active == null ? IncomeTaxService.DEFAULT_RATE : active.getTaxRate();
        BigDecimal due = taxable.multiply(rate).setScale(2, RoundingMode.HALF_UP);
        BigDecimal provisioned = incomeTaxService.provisionedBefore(ym.getYear());

        if (due.subtract(provisioned).signum() <= 0 && due.signum() > 0) {
            return PeriodCloseCheckResult.pass("年累计应纳税额 " + money(due)
                    + " 已预缴 " + money(provisioned) + "，本季无需再预缴");
        }
        if (taxable.signum() <= 0) {
            return PeriodCloseCheckResult.pass(profit.signum() < 0
                    ? "本年累计利润总额为负 " + money(profit) + "，无需预缴"
                    : "本年累计利润总额为 0，无需预缴");
        }

        BigDecimal gap = due.subtract(provisioned).setScale(2, RoundingMode.HALF_UP);
        if (active == null) {
            return PeriodCloseCheckResult.fail(
                    "季度 " + quarter + " 年累计应纳税额 " + money(due)
                            + "（利润 " + money(taxable) + " × 税率 " + pct(rate)
                            + "），本期未预缴企业所得税：如确认无需预缴可填原因放行",
                    1, gap,
                    List.of(PeriodCloseCheckResult.Item.of(period, gap,
                            "到「企业所得税」页面按 " + period + " 计提预缴")));
        }

        BigDecimal recorded = nz(active.getCurrentAmount()).setScale(2, RoundingMode.HALF_UP);
        BigDecimal recordedTotal = nz(active.getTaxAmount()).setScale(2, RoundingMode.HALF_UP);
        if (recordedTotal.subtract(due).abs().compareTo(TOLERANCE) <= 0) {
            return PeriodCloseCheckResult.pass("已预缴（" + active.getDocNo() + "，年累计应纳 "
                    + money(recordedTotal) + "）");
        }
        return PeriodCloseCheckResult.fail(
                "已预缴单 " + active.getDocNo() + " 的年累计应纳税额 " + money(recordedTotal)
                        + " 与当前利润表算出的 " + money(due)
                        + " 不一致（差 " + money(recordedTotal.subtract(due))
                        + "）：请作废后按当前利润表重新计提（本次单里记 " + money(recorded) + "）",
                1, recordedTotal.subtract(due).abs(),
                List.of(PeriodCloseCheckResult.Item.of(period, recordedTotal.subtract(due).abs(),
                        "作废 " + active.getDocNo() + " 后重新计提")));
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    /** 界面文案用金额：账内 4 位，给用户看 2 位（坑 42） */
    private static String money(BigDecimal v) {
        return nz(v).setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    /** 界面文案用税率：0.25 → 25% */
    private static String pct(BigDecimal rate) {
        return nz(rate).multiply(BigDecimal.valueOf(100)).stripTrailingZeros().toPlainString() + "%";
    }
}
