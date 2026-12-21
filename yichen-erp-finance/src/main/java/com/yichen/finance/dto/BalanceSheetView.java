package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 资产负债表视图：期末 / 年初两列 + 平衡校验。
 * <p>
 * diff = 资产合计 − （负债合计 + 所有者权益合计）；不平是数据问题（科目 category 缺失或非法），
 * 照实返回而不是抛异常，让用户能自己定位。
 */
@Data
public class BalanceSheetView {
    /** 报表日（期末列的截至日） */
    private LocalDate date;
    /** 年初列的截至日（date 所在年度 1 月 1 日 − 1 天） */
    private LocalDate beginDate;
    private List<BalanceSheetRow> rows;
    /** 有余额但没被任何报表行覆盖的科目（新增科目忘了配行时会出现在这里） */
    private List<UnmappedRow> unmapped;
    private BigDecimal totalAssets;
    private BigDecimal totalLiabilities;
    private BigDecimal totalEquity;
    /** 负债和所有者权益合计 = totalLiabilities + totalEquity */
    private BigDecimal totalLiabEquity;
    private BigDecimal diff;
    private Boolean balanced;

    @Data
    public static class UnmappedRow {
        private String code;
        private String name;
        private String category;
        /** 该科目在其方向上的净额（ASSET/EXPENSE 借−贷，其余贷−借） */
        private BigDecimal endAmount;
        private BigDecimal beginAmount;
    }
}
