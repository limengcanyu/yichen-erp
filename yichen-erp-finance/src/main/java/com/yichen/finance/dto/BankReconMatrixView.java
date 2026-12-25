package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 月结对账矩阵（M82）：行 = 银行科目，列 = 最近 N 个自然月（末列固定为当月）。
 *
 * <p><b>格状态词是「自平」不是「相符」</b>（D6）：矩阵只能判
 * {@code 期末 = 期初 + 收入 − 支出}（对账单自身是否自洽）；
 * 真正的「相符」要算四类未达项（M81 调节表的 {@code diff}），两者不能混用一个词。</p>
 *
 * <p>矩阵<b>不出每格未达数</b>（D7）：每格未达都要按「该期间期末为 t1、最早已确认期间首日为 t0」重算，
 * 账户数 × 期间数 次查询。未达只在点开「账户 + 期间」后由 {@code open-items} 算一次。</p>
 */
@Data
public class BankReconMatrixView {

    /** 期间列，升序，格式 yyyy-MM，末列 = 当月 */
    private List<String> periods;
    private List<MatrixRow> rows;
    /** 账户数超过上限被截断 */
    private Boolean truncated;
    private LocalDateTime generatedAt;

    @Data
    public static class MatrixRow {
        private String accountCode;
        private String accountName;
        private List<MatrixCell> cells;
    }

    @Data
    public static class MatrixCell {
        private String period;
        /** OK / MISMATCH / DRAFT / MISSING / CURRENT */
        private String status;
        private String statementNo;
        private Integer lineCount;
        private BigDecimal begin;
        private BigDecimal end;
        private BigDecimal inTotal;
        private BigDecimal outTotal;
        /** 期末 − (期初 + 收入 − 支出)，自平则 0 */
        private BigDecimal selfDiff;
    }

    public static final String OK = "OK";
    public static final String MISMATCH = "MISMATCH";
    public static final String DRAFT = "DRAFT";
    public static final String MISSING = "MISSING";
    public static final String CURRENT = "CURRENT";
}
