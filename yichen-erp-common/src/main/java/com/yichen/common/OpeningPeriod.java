package com.yichen.common;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;

/**
 * 「账套启用期间 ↔ 期初日期」的单一换算口径（M54）。
 *
 * <p>期初日期 = 启用期间首日 − 1 天（例：2026-12 启用 → 2026-11-30），
 * 期末余额口径上它就是「12 月 1 日之前的累计」。
 *
 * <p><b>为什么放 common</b>：期初凭证在 finance（M34 {@code OpeningBalanceService}）、
 * 期初库存在 inventory（M54 {@code StockOpeningService}），而业务模块之间不互相依赖。
 * 同一个换算写两份早晚一边改了另一边漏改（AGENTS.md 坑 61），所以抽到这里由两处共用。
 */
public final class OpeningPeriod {

    private OpeningPeriod() {
    }

    /**
     * 启用期间 → 期初日期；格式错或晚于本月都抛 {@link BusinessException}。
     *
     * @param period yyyy-MM
     */
    public static LocalDate openingDate(String period) {
        YearMonth ym;
        try {
            ym = YearMonth.parse(period);
        } catch (DateTimeParseException | NullPointerException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "启用期间格式必须是 yyyy-MM：" + period);
        }
        if (ym.isAfter(YearMonth.now())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "启用期间不能是未来月份：" + period);
        }
        return ym.atDay(1).minusDays(1);
    }

    /** 只校验格式与范围、返回原值（给「保存后再拼 biz_no」这种场景用） */
    public static String requireValid(String period) {
        openingDate(period);
        return period;
    }
}
