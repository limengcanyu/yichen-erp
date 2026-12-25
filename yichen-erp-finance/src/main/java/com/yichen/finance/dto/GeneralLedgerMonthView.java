package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 总账的一个自然月（M74）。口径同用友/金蝶的月度总账：月初余额 + 本月借/贷 = 月末余额。
 *
 * <p>{@link #partial}：该月尚未结束（`to` 被 cap 到今天），此时「月末余额」其实是「截至今天」，
 * 不标注就是字段名撒谎（{@code docs/general-ledger-design.md} D8）。</p>
 */
@Data
public class GeneralLedgerMonthView {
    /** YYYY-MM */
    private String month;
    private BigDecimal openingBalance = BigDecimal.ZERO;
    private BigDecimal debit = BigDecimal.ZERO;
    private BigDecimal credit = BigDecimal.ZERO;
    private BigDecimal closingBalance = BigDecimal.ZERO;
    private String closingDirection;
    /** 当月该科目的凭证张数（{@code COUNT(DISTINCT voucher_id)}，不是分录行数）——「为什么这个月没数」一眼可查 */
    private Integer voucherCount = 0;
    /** 该月未结（`to` 落在本月且本月还没完） */
    private Boolean partial = false;
}
