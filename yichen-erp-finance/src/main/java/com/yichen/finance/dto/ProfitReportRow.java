package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 经营利润报表（按日期范围统计已记账凭证）
 */
@Data
public class ProfitReportRow {
    private BigDecimal revenue = BigDecimal.ZERO;
    private BigDecimal cost = BigDecimal.ZERO;
    private BigDecimal grossProfit = BigDecimal.ZERO;
    /** 毛利率（百分数，保留 2 位） */
    private BigDecimal margin = BigDecimal.ZERO;
}
