package com.yichen.finance.service.check;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.spi.PeriodCloseCheck;
import com.yichen.common.spi.PeriodCloseCheckResult;
import com.yichen.finance.entity.FinInventoryImpairment;
import com.yichen.finance.mapper.FinInventoryImpairmentMapper;
import com.yichen.finance.mapper.ImpairmentMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 本期有存货结存但未计提跌价准备（M73，WARN）。
 *
 * <p>为什么是 WARN 不是 BLOCK：确实可能存在「全部物料都涨价 / 都按成本以上能卖掉」的月份，
 * 硬拦会逼财务造一张 0 金额的计提单；而且给已有流程加硬拦等于给过去所有关账用例加前置条件。
 *
 * <p>判据刻意<b>不</b>用「1471 有没有凭证」：转回期会出「借 1471 贷 6702」的凭证但 1471 余额反而减少，
 * 用余额判断会在「准备已提足、本期无变化」的月份误报。正确判据是「本期有没有一张 POSTED 的计提单」——
 * 「本期无需计提」这个结论本身就要留痕（{@code delta=0} 的单据也是 POSTED）。
 *
 * <p>本期有存货的判断用流水累计净额（与 M73 D1 同一口径），不用 {@code inv_stock} 台账口径，
 * 否则会出现「清单说没存货、跌价页面说有一堆」的两套数字。
 */
@Component
@RequiredArgsConstructor
public class ImpairmentNotProvisionedCheck implements PeriodCloseCheck {

    private static final BigDecimal ZERO_TOLERANCE = new BigDecimal("0.01");

    private final ImpairmentMapper stockMapper;
    private final FinInventoryImpairmentMapper impairmentMapper;

    @Override
    public String code() {
        return IMPAIRMENT_NOT_PROVISIONED;
    }

    @Override
    public String name() {
        return "存货跌价未计提";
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
        // to 是下月首日（不含）→ 期末日 = to − 1 天
        LocalDate asOf = to.minusDays(1);
        List<ImpairmentMapper.MaterialStockRow> rows = stockMapper.selectMaterialStock(
                to.atStartOfDay(), asOf.minusMonths(12), to);

        BigDecimal totalCost = BigDecimal.ZERO;
        int stockMaterials = 0;
        for (ImpairmentMapper.MaterialStockRow row : rows) {
            BigDecimal qty = row.getQty() == null ? BigDecimal.ZERO : row.getQty();
            if (qty.signum() <= 0) {
                continue;
            }
            stockMaterials++;
            BigDecimal cost = row.getCostAmount() == null ? BigDecimal.ZERO : row.getCostAmount();
            totalCost = totalCost.add(cost);
        }

        if (stockMaterials == 0) {
            return PeriodCloseCheckResult.pass("期末无存货结余");
        }
        if (totalCost.abs().compareTo(ZERO_TOLERANCE) < 0) {
            // 有数量、没金额：说明记账链路有缺口，不是「存货不值钱」。—— 这是账务问题，交给 UNBOOKED_STOCK 报，
            // 本检查项不该在这里再加一条噪音。
            return PeriodCloseCheckResult.pass("期末存货账面成本为 0（记账缺口见未记账流水）");
        }

        FinInventoryImpairment posted = impairmentMapper.selectOne(
                new LambdaQueryWrapper<FinInventoryImpairment>()
                        .eq(FinInventoryImpairment::getPeriod, period)
                        .eq(FinInventoryImpairment::getStatus, FinInventoryImpairment.STATUS_POSTED)
                        .last("LIMIT 1"));
        if (posted != null) {
            return PeriodCloseCheckResult.pass("已计提（" + posted.getDocNo() + "）");
        }

        return PeriodCloseCheckResult.fail(
                "本期期末存货成本 " + totalCost.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()
                + "，未计提跌价准备（如确认无需计提可填原因放行）",
                1, totalCost,
                List.of(PeriodCloseCheckResult.Item.of(period, totalCost,
                        "到「存货跌价」页面生成本期计提单（无需计提也要生成一张差额为 0 的单据留痕）")));
    }
}
