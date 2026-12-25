package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 科目明细账（M74）：期初 + 逐笔 + 本期合计 / 本年累计 + 期末。
 *
 * <p><b>期初不在 {@code rows} 里</b>（{@code docs/general-ledger-design.md} D4）：混进去会污染
 * 「本期合计」、页码偏移、行数统计三处，前端在表头下方单独粘一行。</p>
 *
 * <p><b>期末余额与 {@code FinanceService.subjectBalance(from,to)} 的 balance 必须逐字相等</b>——
 * 同区间下这是硬不变量（{@code LedgerTest.closingMatchesSubjectBalance}）。</p>
 */
@Data
public class LedgerView {
    private String subjectCode;
    private String subjectName;
    private String category;
    private Boolean includeChildren;
    /** 实际纳入的下级科目编码（含末端子码，不含自身；为空表示没有下级） */
    private List<String> childCodes = new ArrayList<>();

    /** 期初（带符号，口径同 {@code SubjectBalanceRow.openingBalance}） */
    private BigDecimal openingBalance = BigDecimal.ZERO;
    private String openingDirection;

    private List<LedgerRowView> rows = new ArrayList<>();

    /** 区间内借方合计 / 贷方合计 */
    private BigDecimal periodDebit = BigDecimal.ZERO;
    private BigDecimal periodCredit = BigDecimal.ZERO;

    /** 本年累计（{@code to} 所在年度的 1-1 ~ to），跨年查询按 to 的年度算 */
    private BigDecimal yearDebit = BigDecimal.ZERO;
    private BigDecimal yearCredit = BigDecimal.ZERO;
    private LocalDate yearFrom;
    private LocalDate yearTo;

    /** 期末 = 期初 + 本期净额（末行余额，与 {@code rows} 最后一行相等） */
    private BigDecimal closingBalance = BigDecimal.ZERO;
    private String closingDirection;

    /**
     * {@code to} 之后该科目还有多少分录（D17）：真机有 1 张 2026-12-31 的结转凭证，
     * 静默漏掉会让损益类科目显示「收入科目却是借方余额」，用户只会认为账错。
     */
    private Integer futureCount = 0;
    private BigDecimal futureDebit = BigDecimal.ZERO;
    private BigDecimal futureCredit = BigDecimal.ZERO;

    private Integer totalRows = 0;
}
