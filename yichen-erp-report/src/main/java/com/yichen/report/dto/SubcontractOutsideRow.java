package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/** 在外物资余额（M61）：一行一个供应商。 */
@Data
public class SubcontractOutsideRow {

    private Long supplierId;
    private String supplierName;
    /** 在供应商处的料（金额） */
    private BigDecimal outsideAmount = BigDecimal.ZERO;
    /** 占用该余额的单据数 */
    private long docCount;
    /** 涉及单据里最早的业务日期（委外日期最小值） */
    private LocalDate earliestDate;
    /** 最早的最后变动日（最早「多久没动」的那张） */
    private LocalDate earliestMoveDate;
    /** 最晚的最后变动日 */
    private LocalDate lastMoveDate;
    /** 最长在外天数 */
    private Integer maxDaysOutside;

    /** 账龄分档（按最后变动日到 asOf） */
    private BigDecimal bucket0to30 = BigDecimal.ZERO;
    private BigDecimal bucket31to60 = BigDecimal.ZERO;
    private BigDecimal bucket61to90 = BigDecimal.ZERO;
    private BigDecimal bucketOver90 = BigDecimal.ZERO;
}
