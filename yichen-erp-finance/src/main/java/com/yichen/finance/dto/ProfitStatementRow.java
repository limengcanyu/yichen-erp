package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 利润表一行。
 * <p>{@code kind}：INCOME / EXPENSE / SUBTOTAL；{@code level}：0 主项、1「其中/费用」缩进、2 二级缩进；
 * {@code subtotal=true} 的行是营业利润/利润总额/净利润，由明细行加总得出（口径见 docs/profit-statement-design.md §6.4）。
 */
@Data
public class ProfitStatementRow {
    private String key;
    private String name;
    private String kind;
    private int level;
    private boolean subtotal;
    /** 本期金额（收入为贷方净额，费用为借方净额，均为正数；小计行可正可负） */
    private BigDecimal current = BigDecimal.ZERO;
    /** 本年累计（1 月 1 日至期末） */
    private BigDecimal ytd = BigDecimal.ZERO;
}
