package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 银行流水行入参（M81）：金额只传正数，方向由哪个字段非零决定。
 *
 * <p>不做「带符号金额」：一条流水要么收要么付，两个字段都为正、其中一个为 0，
 * 与 {@code fin_bank_statement_line} 上的 CHECK 约束同一口径（坑 35/44 的纪律）。
 */
@Data
public class BankStatementLineRequest {

    /** 银行交易日期：必须落在对账单期间内 */
    private LocalDate tradeDate;
    private String summary;
    /** 对方户名 */
    private String counterparty;
    /** 银行流水号/回单号 */
    private String refNo;
    /** 收入（正数） */
    private BigDecimal inAmount;
    /** 支出（正数） */
    private BigDecimal outAmount;
    /** 银行给的当日余额，可空 */
    private BigDecimal balance;
}
