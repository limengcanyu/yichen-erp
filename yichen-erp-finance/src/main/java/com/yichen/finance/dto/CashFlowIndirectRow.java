package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 间接法（净利润调节表）的一行。
 * <p>
 * 口径见 docs/cash-flow-indirect-design.md §4：8 行固定结构 + 小计，
 * 行数固定是为了让「本期没有发生」也以 0 呈现，而不是整行消失。
 */
@Data
public class CashFlowIndirectRow {

    /** NET_PROFIT / DEPRECIATION / DISPOSAL / INVENTORY / AR / AP / OTHER / OPERATING_NET */
    private String key;
    private String name;
    private BigDecimal amount;
    /** 1 = 普通行，2 = 小计行 */
    private Integer level;
    private Boolean subtotal;

    public static CashFlowIndirectRow of(String key, String name, BigDecimal amount, int level) {
        CashFlowIndirectRow row = new CashFlowIndirectRow();
        row.setKey(key);
        row.setName(name);
        row.setAmount(amount);
        row.setLevel(level);
        row.setSubtotal(level >= 2);
        return row;
    }
}
