package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 总账（M74）：单科目 × 按自然月汇总。
 *
 * <p><b>只做单科目</b>（{@code docs/general-ledger-design.md} D9）：「全部科目 × 各月」矩阵就是已有的
 * 科目余额表（{@code SubjectBalance.vue}），并存会给出两个页面两个数字。</p>
 *
 * <p>{@link #months} <b>覆盖区间内每个自然月</b>，无发生额的月份也出行（真机 2026-10 / 2026-11
 * 对 1405 全空），否则总账会「9 月直接跳 12 月」。</p>
 */
@Data
public class GeneralLedgerView {
    private String subjectCode;
    private String subjectName;
    private String category;
    private Boolean includeChildren;
    private List<String> childCodes = new ArrayList<>();

    /** 数据截止日（= min(to 归整后的月末, 今天)） */
    private LocalDate asOf;
    /** 归整后的实际区间（月初 ~ 月末/今天），前端用来显示「2026-01-01 ~ 2026-12-25」 */
    private LocalDate from;
    private LocalDate to;

    private List<GeneralLedgerMonthView> months = new ArrayList<>();

    /** 合计：各月借方相加 / 各月贷方相加 / 末月月末余额 */
    private BigDecimal totalDebit = BigDecimal.ZERO;
    private BigDecimal totalCredit = BigDecimal.ZERO;
    private BigDecimal closingBalance = BigDecimal.ZERO;
    private String closingDirection;

    /** {@code to} 之后该科目还有多少分录（D17） */
    private Integer futureCount = 0;
    private BigDecimal futureDebit = BigDecimal.ZERO;
    private BigDecimal futureCredit = BigDecimal.ZERO;
}
