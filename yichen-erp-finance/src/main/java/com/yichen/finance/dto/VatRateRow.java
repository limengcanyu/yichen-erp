package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 增值税申报底稿的一档税率（M147）：销项或进项在某个税率上的净额与税额 */
@Data
public class VatRateRow {

    /** OUTPUT 销项 / INPUT 进项 */
    private String direction;
    /** 税率档（0.1300 等）；{@code null} 不会出现在这里（历史行走 {@link VatHistoryRow}） */
    private BigDecimal taxRate;
    /** 行数（出库 + 入库 + 退货，退货已取负） */
    private Integer lineCount;
    /** 不含税金额（退货取负） */
    private BigDecimal netAmount;
    /** 税额（退货取负） */
    private BigDecimal taxAmount;
    /** 价税合计（退货取负） */
    private BigDecimal amount;
}
