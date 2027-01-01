package com.yichen.finance.service.check;

import com.yichen.common.spi.PeriodCloseCheck;
import com.yichen.common.spi.PeriodCloseCheckResult;
import com.yichen.finance.mapper.FinPayableMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 应付行价税分离不一致（M144，WARN）：{@code net_amount + tax_amount ≠ amount}。
 *
 * <p>写入点统一走 {@code TaxSplit}（价内拆分，{@code tax = amount − net}），所以正常数据恒等。
 * 出现不一致只有三种可能：绕过服务直接改库、新链路自己拼了拆分、列精度被改。
 * 本检查只做「发现」，修法是把那行改回一致（或按单据重新生成应付）。</p>
 *
 * <p>为什么 WARN：硬拦会把当月关账卡死在一个数据行上，而这一步的实质是「让人看见」。
 * 与 {@code BAD_DEBT_NOT_PROVISIONED}、{@code IMPAIRMENT_NOT_PROVISIONED} 同为 WARN 家族。</p>
 */
@Component
@RequiredArgsConstructor
public class TaxSplitInconsistentCheck implements PeriodCloseCheck {

    private final FinPayableMapper payableMapper;

    @Override
    public String code() {
        return TAX_SPLIT_INCONSISTENT;
    }

    @Override
    public String name() {
        return "应付价税分离不一致";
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
        List<Map<String, Object>> rows = payableMapper.selectTaxSplitInconsistent();
        if (rows.isEmpty()) {
            return PeriodCloseCheckResult.pass("应付行价税分离一致（净额 + 税额 = 含税合计）");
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
                "有 " + rows.size() + " 条应付的价税分离对不上，差额合计 " + totalDiff.toPlainString()
                        + "：正常写入不可能出现，请核对这些行的来源（绕过服务改库 / 新链路自己拆的）",
                rows.size(), totalDiff, items);
    }

    private static BigDecimal dec(Object v) {
        return v instanceof BigDecimal b ? b : new BigDecimal(String.valueOf(v == null ? "0" : v));
    }
}
