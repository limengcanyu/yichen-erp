package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 年度结转的状态/结果：一个租户一个年度最多一张年结凭证（biz_type=YEAR_CLOSING、biz_id={year}）。
 * <p>设计见 docs/year-closing-design.md。
 */
@Data
public class YearClosingView {

    /** 年度（自然年） */
    private Integer year;

    /** 该年度 12 月是否已关账（年结前置 1） */
    private Boolean decemberClosed = false;

    /** 该年度 12 月是否已结转损益（年结前置 2） */
    private Boolean decemberTransferred = false;

    /**
     * 4103 本年利润在该年度末（{year}-12-31）的时点余额，正数=累计盈利、负数=累计亏损。
     * <p>已年结时这里是 <b>当前</b> 余额（通常为 0），历史结转金额看 {@link #amount}。
     */
    private BigDecimal yearProfit = BigDecimal.ZERO;

    /** 四条前置是否全满足且 yearProfit != 0 */
    private Boolean closable = false;

    /** 不可年结的原因（给人看的一句话）；closable=true 时为空 */
    private String blockedReason;

    /** NONE 未年结 / POSTED 已年结 */
    private String status = "NONE";

    private String voucherNo;

    private LocalDate voucherDate;

    /** 年结凭证借贷合计（= |yearProfit|） */
    private BigDecimal amount = BigDecimal.ZERO;

    private Integer lineCount = 0;
}
