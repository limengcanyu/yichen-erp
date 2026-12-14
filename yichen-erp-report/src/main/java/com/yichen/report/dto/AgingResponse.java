package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** 应收/应付账龄汇总 + 明细 */
@Data
public class AgingResponse {
    private String type;
    private LocalDate asOf;
    private BigDecimal total = BigDecimal.ZERO;
    private BigDecimal notDue = BigDecimal.ZERO;
    private BigDecimal d1To30 = BigDecimal.ZERO;
    private BigDecimal d31To60 = BigDecimal.ZERO;
    private BigDecimal d61To90 = BigDecimal.ZERO;
    private BigDecimal over90 = BigDecimal.ZERO;
    private long invoiceCount;
    private List<AgingRow> rows = new ArrayList<>();
}
