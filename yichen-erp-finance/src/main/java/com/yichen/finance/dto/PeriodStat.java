package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 按期间聚合的凭证统计（一次 GROUP BY 取回，用于期间列表自证借贷平衡）
 */
@Data
public class PeriodStat {
    private String period;
    private Long voucherCount;
    private BigDecimal debitTotal;
    private BigDecimal creditTotal;
}
