package com.yichen.finance.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;

/**
 * 现金流量表行：一个「现金流量项目」在本期的净额（流入了正、流出为负）。
 * <p>
 * 中国准则直接法主表只列净额（如「销售商品、提供劳务收到的现金」是收减退的净额），
 * 所以不拆 inflow / outflow 两列。见 docs/cash-flow-design.md C2
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class CashFlowRow {
    /** 现金流量项目名，取自 fin_account.cash_flow_item */
    private String item;
    /** 本期净额：流入为正、流出为负 */
    private BigDecimal amount;
}
