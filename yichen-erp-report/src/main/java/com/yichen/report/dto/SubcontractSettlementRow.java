package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 委外加工费结算（M62）：按供应商汇总的一行。
 *
 * <p>「应计 / 已付 / 未付」三列在供应商维度是各收货单之和；未付为负说明某张单已付超过应计，
 * 这时 {@code problemCount} 会 &gt; 0，页面要能点进去看是哪张单。
 */
@Data
public class SubcontractSettlementRow {

    private Long supplierId;
    private String supplierName;

    /** 有加工费的收货单数（processing_amount &gt; 0） */
    private int docCount;
    /** 应计加工费合计 */
    private BigDecimal accruedAmount = BigDecimal.ZERO;
    /** 已付合计 */
    private BigDecimal settledAmount = BigDecimal.ZERO;
    /** 未付合计（可为负，负数是账脏） */
    private BigDecimal unpaidAmount = BigDecimal.ZERO;
    /** 已开票合计（发票净额重放，M63） */
    private BigDecimal invoicedAmount = BigDecimal.ZERO;
    /** 未开票合计（可为负） */
    private BigDecimal uninvoicedAmount = BigDecimal.ZERO;
    /** 逾期未付金额（未付 &gt; 0 且已过到期日的那部分） */
    private BigDecimal overdueAmount = BigDecimal.ZERO;
    /** 最长逾期天数（0 = 没逾期） */
    private int maxOverdueDays;
    /** 最早到期日（未结行里最早的那个） */
    private LocalDate earliestDueDate;
    /** 该供应商被体检命中的问题数（缺应付 / 金额不等 / 已开票金额不符） */
    private int problemCount;
}
