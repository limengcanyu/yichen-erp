package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 企业所得税季度预缴单视图（M150）。列表与详情共用同一个出口（坑 58）。
 */
@Data
public class IncomeTaxView {

    private Long id;
    private String docNo;
    private String period;
    private String quarter;
    private LocalDate asOfDate;

    private BigDecimal yearProfit;
    private BigDecimal taxRate;
    private BigDecimal taxAmount;
    private BigDecimal provisionedBefore;
    private BigDecimal currentAmount;

    private Long voucherId;
    private String voucherNo;
    private String status;
    private Long reversedVoucherId;
    private String reversedVoucherNo;
    private LocalDate reversedDate;
    private String remark;
}
