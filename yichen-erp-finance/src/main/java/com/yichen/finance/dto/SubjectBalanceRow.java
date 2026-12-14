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
    /** 余额方向：ASSET/EXPENSE 借-贷，LIABILITY/INCOME 贷-借 */
    private BigDecimal balance;
}
