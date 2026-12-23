package com.yichen.inventory.service.check;

import com.yichen.common.spi.PeriodCloseCheck;
import com.yichen.common.spi.PeriodCloseCheckResult;
import com.yichen.inventory.dto.StockOpeningView;
import com.yichen.inventory.service.StockOpeningService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 期初库存金额与总账存货科目的勾稽（M58，WARN）。
 *
 * <p>复用 M54 的 {@link StockOpeningService#view()}：它已经算好「期初库存合计」与
 * 「期初凭证 1403+1405 借方净额」的差额，这里只负责把它翻译成关账检查项，
 * <b>不重新实现对账口径</b>（设计 Q10：零重复实现）。</p>
 *
 * <p>三种「不适用」都按通过处理，不能拿不适用当红灯：期初还没录、总账侧不可用（finance 缺席）。</p>
 */
@Component
@RequiredArgsConstructor
public class StockOpeningMismatchCheck implements PeriodCloseCheck {

    private static final BigDecimal TOLERANCE = new BigDecimal("0.01");

    private final StockOpeningService stockOpeningService;

    @Override
    public String code() {
        return OPENING_STOCK_MISMATCH;
    }

    @Override
    public String name() {
        return "期初库存与总账勾稽";
    }

    @Override
    public String module() {
        return "inventory";
    }

    @Override
    public Severity severity() {
        return Severity.WARN;
    }

    @Override
    public int order() {
        return 30;
    }

    @Override
    public PeriodCloseCheckResult check(String period, LocalDate from, LocalDate to) {
        StockOpeningView view = stockOpeningService.view();
        if (!view.isExists()) {
            return PeriodCloseCheckResult.pass("未录期初库存");
        }
        BigDecimal diff = view.getDifference();
        if (diff == null) {
            return PeriodCloseCheckResult.pass("总账侧不可用，未勾稽");
        }
        if (diff.abs().compareTo(TOLERANCE) < 0) {
            return PeriodCloseCheckResult.pass("无");
        }
        List<PeriodCloseCheckResult.Item> items = List.of(PeriodCloseCheckResult.Item.of(
                "期初-" + (view.getPeriod() == null ? "" : view.getPeriod()),
                diff,
                "期初库存 ¥" + plain(view.getTotalAmount()) + " / 总账存货 ¥" + plain(view.getGlStockAmount())));
        return PeriodCloseCheckResult.fail(
                "期初库存与总账存货差 ¥" + plain(diff.abs()), 1, diff, items);
    }

    private String plain(BigDecimal v) {
        return v == null ? "-" : v.stripTrailingZeros().toPlainString();
    }
}
