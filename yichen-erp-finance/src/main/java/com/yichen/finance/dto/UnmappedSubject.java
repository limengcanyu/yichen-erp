package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 未映射到利润表任何行的损益科目（有发生额但不在模板里）。
 * <p>它们的合计已计入「其他损益（未映射）」行并进入营业利润，因此净利润仍然等于全部损益净额；
 * 这个列表只是告诉用户「去补一下映射」，不是「漏算了多少钱」。
 */
@Data
public class UnmappedSubject {
    private String subjectCode;
    private String subjectName;
    private String category;
    private BigDecimal current = BigDecimal.ZERO;
    private BigDecimal ytd = BigDecimal.ZERO;
}
