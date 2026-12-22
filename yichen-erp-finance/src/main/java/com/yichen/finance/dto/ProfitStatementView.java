package com.yichen.finance.dto;

import lombok.Data;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 利润表（损益表）视图：固定 21 行 + 3 个小计 + 指标 + 未映射提示。
 * <p>行数固定（缺科目显示 0），前端不做「过滤空行」——空行本身就是「本期没有发生」的表达。
 */
@Data
public class ProfitStatementView {
    /** 本期起 */
    private LocalDate from;
    /** 本期止 */
    private LocalDate to;
    /** 本年累计起（恒为 to 所在年的 1 月 1 日） */
    private LocalDate yearStart;
    private List<ProfitStatementRow> rows = new ArrayList<>();
    private ProfitStatementMetrics metrics = new ProfitStatementMetrics();
    private List<UnmappedSubject> unmapped = new ArrayList<>();
    /** 无未映射科目时为 true */
    private boolean balanced = true;
}
