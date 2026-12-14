package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 核销请求
 */
@Data
public class SettleRequest {
    private BigDecimal amount;
    private LocalDate settleDate;
    /** CASH / BANK / OTHER */
    private String method;
    private String remark;
}
