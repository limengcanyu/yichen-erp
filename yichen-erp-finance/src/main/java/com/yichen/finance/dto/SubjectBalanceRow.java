package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 科目余额表行：统计已记账凭证（VOID 不计入）
 */
@Data
public class SubjectBalanceRow {
    private String subjectCode;
    private String subjectName;
    private String category;
    private BigDecimal debitTotal;
    private BigDecimal creditTotal;
    /** 期初余额：查询起始日之前的累计（方向：ASSET/EXPENSE 借-贷，LIABILITY/INCOME/EQUITY 贷-借） */
    private BigDecimal openingBalance;
    /** 期末余额 = 期初余额 ± 本期净发生额，方向同上 */
    private BigDecimal balance;
}
