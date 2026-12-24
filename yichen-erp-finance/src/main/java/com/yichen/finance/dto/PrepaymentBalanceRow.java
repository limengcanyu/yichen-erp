package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 按供应商汇总的预付余额（M64） */
@Data
public class PrepaymentBalanceRow {
    private Long supplierId;
    private String supplierName;
    private BigDecimal totalAmount;
    private BigDecimal appliedAmount;
    private BigDecimal unappliedAmount;
    private Integer count;
}
