package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 期末结转损益的结果/状态：一期最多一张结转凭证
 */
@Data
public class ClosingView {
    private String period;
    /** NONE 未结转 / POSTED 已结转 / VOID 已冲销（占位，需反结转才能重结） */
    private String closingStatus = "NONE";
    private String voucherNo;
    private LocalDate voucherDate;
    /** 借贷合计（= 各损益科目余额绝对值之和） */
    private BigDecimal totalAmount = BigDecimal.ZERO;
    /** 分录数（损益科目条数 + 4103 一条） */
    private Integer lineCount = 0;
}
