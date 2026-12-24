package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/** 用预付款冲抵某张应付（M64） */
@Data
public class PrepaymentApplyRequest {
    private Long payableId;
    private BigDecimal amount;
    /** 冲抵日期：默认今天，决定这笔冲抵落在哪个期间 */
    private LocalDate settleDate;
    private String remark;
}
