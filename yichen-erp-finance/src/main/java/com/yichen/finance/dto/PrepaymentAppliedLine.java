package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/** 预付单详情里的一条冲抵记录（来自 fin_settlement，method=PREPAY） */
@Data
public class PrepaymentAppliedLine {
    private Long settlementId;
    private Long payableId;
    private String payableDocNo;
    private BigDecimal amount;
    private LocalDate settleDate;
    /** NORMAL / REVERSED */
    private String status;
    private LocalDate reversedDate;
    private String voucherDocNo;
    private String remark;
}
