package com.yichen.sales.service.check;

import com.yichen.common.spi.PeriodCloseCheck;
import com.yichen.common.spi.PeriodCloseCheckResult;
import com.yichen.sales.mapper.SalesDeliveryItemMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 销售出库行价税分离不一致（M145，WARN）。
 *
 * <p>与 finance 侧的 {@code ReceivableTaxSplitInconsistentCheck}（查 {@code fin_receivable}）同码不同源。
 * 入库行与出库行都是税额的<b>源头</b>：凭证就是按行拼的，行错了等于凭证本身错，
 * 必须单独看得见（SPI 允许多实现按 code 合并，见接口注释）。</p>
 */
@Component
@RequiredArgsConstructor
public class DeliveryTaxSplitInconsistentCheck implements PeriodCloseCheck {

    private final SalesDeliveryItemMapper deliveryItemMapper;

    @Override
    public String code() {
        return TAX_SPLIT_INCONSISTENT;
    }

    @Override
    public String name() {
        return "出库行价税分离不一致";
    }

    @Override
    public String module() {
        return "sales";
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
        List<Map<String, Object>> rows = deliveryItemMapper.selectTaxSplitInconsistent();
        if (rows.isEmpty()) {
            return PeriodCloseCheckResult.pass("出库行价税分离一致（净额 + 税额 = 含税合计）");
        }
        BigDecimal totalDiff = BigDecimal.ZERO;
        List<PeriodCloseCheckResult.Item> items = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            BigDecimal amount = dec(row.get("amount"));
            BigDecimal net = dec(row.get("net_amount"));
            BigDecimal tax = dec(row.get("tax_amount"));
            BigDecimal diff = net.add(tax).subtract(amount).abs().setScale(2, RoundingMode.HALF_UP);
            totalDiff = totalDiff.add(diff);
            items.add(PeriodCloseCheckResult.Item.of(String.valueOf(row.get("doc_no")), diff,
                    "净额 " + net.toPlainString() + " + 税额 " + tax.toPlainString()
                            + " ≠ 合计 " + amount.toPlainString() + "（行 id " + row.get("id") + "）"));
        }
        return PeriodCloseCheckResult.fail(
                "有 " + rows.size() + " 条出库行的价税分离对不上，差额合计 " + totalDiff.toPlainString()
                        + "：正常写入不可能出现，请核对这些行的来源（绕过服务改库 / 新链路自己拆的）",
                rows.size(), totalDiff, items);
    }

    private static BigDecimal dec(Object v) {
        return v instanceof BigDecimal b ? b : new BigDecimal(String.valueOf(v == null ? "0" : v));
    }
}
