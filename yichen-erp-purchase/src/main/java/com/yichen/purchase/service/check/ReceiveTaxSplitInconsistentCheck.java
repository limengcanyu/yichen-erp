package com.yichen.purchase.service.check;

import com.yichen.common.spi.PeriodCloseCheck;
import com.yichen.common.spi.PeriodCloseCheckResult;
import com.yichen.purchase.mapper.PurchaseReceiveItemMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 采购入库行价税分离不一致（M144，WARN）。
 *
 * <p>与 finance 侧 {@code TaxSplitInconsistentCheck} 同码不同源：那条查 {@code fin_payable}，
 * 这条查 {@code purchase_receive_item}。为什么要两个：入库行是税额的<b>源头</b>，
 * 凭证（借 1405 净额 / 借 2221-01 税额）就是按它拼的 —— 应付错了可能只是台账错，
 * 入库行错了等于凭证本身错，必须单独看得见（SPI 允许多实现按 code 合并，见接口注释）。</p>
 */
@Component
@RequiredArgsConstructor
public class ReceiveTaxSplitInconsistentCheck implements PeriodCloseCheck {

    private final PurchaseReceiveItemMapper receiveItemMapper;

    @Override
    public String code() {
        return TAX_SPLIT_INCONSISTENT;
    }

    @Override
    public String name() {
        return "入库行价税分离不一致";
    }

    @Override
    public String module() {
        return "purchase";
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
        List<Map<String, Object>> rows = receiveItemMapper.selectTaxSplitInconsistent();
        if (rows.isEmpty()) {
            return PeriodCloseCheckResult.pass("入库行价税分离一致（净额 + 税额 = 含税合计）");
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
                    "入库行 " + row.get("id") + "：净额 " + net.toPlainString()
                            + " + 税额 " + tax.toPlainString() + " ≠ 合计 " + amount.toPlainString()));
        }
        return PeriodCloseCheckResult.fail(
                "有 " + rows.size() + " 条入库行的价税分离对不上，差额合计 " + totalDiff.toPlainString()
                        + "：这些行的入库凭证（借 1405 / 借 2221-01）是按拆分拼的，请核对来源",
                rows.size(), totalDiff, items);
    }

    private static BigDecimal dec(Object v) {
        return v instanceof BigDecimal b ? b : new BigDecimal(String.valueOf(v == null ? "0" : v));
    }
}
