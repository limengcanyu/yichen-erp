package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 企业侧现金分录视图（M81）：自动匹配候选、手工匹配候选、调节表「企业已记银行未记」明细共用。
 *
 * <p>凭证号 / 业务类型 / 业务单号**一律取 {@code fin_voucher} 头**：
 * {@code fin_voucher_line.doc_no} 从未被写过（坑 129 / M74 D2），取行表那一列一定是空号。
 */
@Data
public class BankVoucherLineView {
    private Long voucherId;
    private String voucherNo;
    private LocalDate voucherDate;
    private String bizType;
    private String bizNo;
    private Long lineId;
    private Integer lineNo;
    private String summary;
    private String subjectCode;
    private BigDecimal debitAmount;
    private BigDecimal creditAmount;
}
