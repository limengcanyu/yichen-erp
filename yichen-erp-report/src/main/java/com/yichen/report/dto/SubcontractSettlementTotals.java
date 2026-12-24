package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 结算视图合计（M62）。
 *
 * <p>合计是<b>当前筛选结果</b>的合计（与 M50 账龄同口径，与 M40「汇总一律全量」相反，坑 64）——
 * 它回答「我现在看到的这些供应商一共还欠多少」，页面内自证，不跟总账对。
 */
@Data
public class SubcontractSettlementTotals {

    private int supplierCount;
    private int docCount;
    private BigDecimal accruedAmount = BigDecimal.ZERO;
    private BigDecimal settledAmount = BigDecimal.ZERO;
    private BigDecimal invoicedAmount = BigDecimal.ZERO;
    private BigDecimal uninvoicedAmount = BigDecimal.ZERO;
    private BigDecimal unpaidAmount = BigDecimal.ZERO;
    private BigDecimal overdueAmount = BigDecimal.ZERO;
    /** 有逾期的供应商数 */
    private int overdueSupplierCount;
}
