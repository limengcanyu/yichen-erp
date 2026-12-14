package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;

@Data
public class InvoiceCreateRequest {
    /** OUTPUT 销项 / INPUT 进项 */
    private String invoiceType;
    private Long targetId;
    private BigDecimal amount;
    private String remark;
}
