package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 税款缴纳单视图（M149）。
 */
@Data
public class TaxPaymentView {

    private Long id;
    private String docNo;
    private String period;
    private LocalDate payDate;
    private String payMethod;

    private BigDecimal vatAmount;
    private BigDecimal cityTax;
    private BigDecimal eduTax;
    private BigDecimal localEduTax;
    /** 企业所得税（M150 加，冲 2221-07） */
    private BigDecimal incomeTaxAmount;
    private BigDecimal totalAmount;

    private Long voucherId;
    private String voucherNo;
    private String status;
    private Long reversedVoucherId;
    private String reversedVoucherNo;
    private LocalDate reversedDate;
    private String remark;

    /** 四项全为 0 时 {@code generate} 不建单，只回原因 */
    private boolean skipped;
    private String reason;
}
