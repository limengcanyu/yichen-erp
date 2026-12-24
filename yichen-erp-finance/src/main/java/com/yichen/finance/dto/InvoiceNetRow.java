package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 「某张应付的进项发票净额」（M63）：正票加、红字减、作废不计。
 *
 * <p>只用于时点重放（{@code ArapService.invoicedMap}），不是发票列表的展示对象。
 */
@Data
public class InvoiceNetRow {

    /** 应付单 id（{@code fin_invoice.target_id}） */
    private Long targetId;

    /** 净额 = Σ 正常票 − Σ 红字票（都只算 ISSUED） */
    private BigDecimal netAmount;
}
