package com.yichen.finance.service.check;

import com.yichen.common.spi.PeriodCloseCheck;
import com.yichen.common.spi.PeriodCloseCheckResult;
import com.yichen.finance.mapper.FinReceivableMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 应收行价税分离不一致（M145，WARN）：{@code net_amount + tax_amount ≠ amount}。
 *
 * <p>与 {@code TaxSplitInconsistentCheck}（查 {@code fin_payable}）、
 * {@code ReceiveTaxSplitInconsistentCheck}（查 {@code purchase_receive_item}）同码不同源。
 * 销售侧为什么要单独一条：退货只冲 {@code amount} 不同步回减净税，会让
 * 「净额 + 税额」停在旧值上——这正是 M144 在采购侧真机踩到的坑 265，
 * 多一条应收侧的检查，销售退货这条路走错时立刻就能看见。</p>
 *
 * <p>为什么 WARN：硬拦会把当月关账卡死在一个数据行上，这一步的实质是「让人看见」。</p>
 */
@Component
@RequiredArgsConstructor
public class ReceivableTaxSplitInconsistentCheck implements PeriodCloseCheck {

    private final FinReceivableMapper receivableMapper;

    @Override
    public String code() {
        return TAX_SPLIT_INCONSISTENT;
    }

    @Override
    public String name() {
        return "应收价税分离不一致";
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
        List<Map<String, Object>> rows = receivableMapper.selectTaxSplitInconsistent();
        if (rows.isEmpty()) {
            return PeriodCloseCheckResult.pass("应收行价税分离一致（净额 + 税额 = 含税合计）");
        }
        BigDecimal totalDiff = BigDecimal.ZERO;
        List<PeriodCloseCheckResult.Item> items = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            BigDecimal amount = dec(row.get("amount"));
            BigDecimal net = dec(row.get("net_amount"));
            BigDecimal tax = dec(row.get("tax_amount"));
            BigDecimal diff = net.add(tax).subtract(amount).abs().setScale(2, RoundingMode.HALF_UP);
            totalDiff = totalDiff.add(diff);
            String bizNo = row.get("biz_no") == null ? "" : String.valueOf(row.get("biz_no"));
            items.add(PeriodCloseCheckResult.Item.of(String.valueOf(row.get("doc_no")), diff,
                    "净额 " + net.toPlainString() + " + 税额 " + tax.toPlainString()
                            + " ≠ 合计 " + amount.toPlainString() + "（业务单 " + bizNo + "）"));
        }
        return PeriodCloseCheckResult.fail(
                "有 " + rows.size() + " 条应收的价税分离对不上，差额合计 " + totalDiff.toPlainString()
                        + "：正常写入不可能出现，请核对这些行的来源（绕过服务改库 / 退货没同步回减净税）",
                rows.size(), totalDiff, items);
    }

    private static BigDecimal dec(Object v) {
        return v instanceof BigDecimal b ? b : new BigDecimal(String.valueOf(v == null ? "0" : v));
    }
}
