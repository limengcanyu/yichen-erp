package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 委外台账合计（M61）：<b>跟筛选</b>的全量合计，不是当前页合计（坑 64）。 */
@Data
public class SubcontractLedgerSummary {

    private long docCount;
    private BigDecimal orderedQty = BigDecimal.ZERO;
    private BigDecimal receivedQty = BigDecimal.ZERO;
    private BigDecimal processingTotal = BigDecimal.ZERO;
    private BigDecimal issuedAmount = BigDecimal.ZERO;
    private BigDecimal receivedComponentAmount = BigDecimal.ZERO;
    private BigDecimal returnedAmount = BigDecimal.ZERO;
    private BigDecimal outsideAmount = BigDecimal.ZERO;
    /** 损耗待处理的金额 */
    private BigDecimal lossAmount = BigDecimal.ZERO;
    /** 已关单但仍有在外料的单数 */
    private long closedWithOutsideCount;
}
