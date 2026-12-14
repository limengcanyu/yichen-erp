package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 单个客户/供应商的应收或应付账龄 */
@Data
public class AgingRow {
    private Long partnerId;
    private String partnerName;
    private BigDecimal total;
    private BigDecimal notDue;
    private BigDecimal d1To30;
    private BigDecimal d31To60;
    private BigDecimal d61To90;
    private BigDecimal over90;
    private long invoiceCount;
}
