package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 生产成本月结视图（M76，见 {@code docs/production-cost-summary-design.md}）。
 *
 * <p>这张表回答三件事：本期成本怎么流动（{@code periodFlow} / {@code ytdFlow}）、
 * 与总账对不对得上（{@code accounts} + {@code wipDiff}）、哪里不对（{@code anomalies}）。
 * 纯查询，零写操作。
 */
@Data
public class ProductionCostSummaryView {

    private String period;
    private LocalDate from;
    private LocalDate to;
    /** 期间未结束（月末晚于今天）：数字会继续变化，页面给黄色提示 */
    private boolean partial;

    /** 本期流动 */
    private ProductionCostFlowView periodFlow = new ProductionCostFlowView();
    /** 累计流动（从最早流水到期末） */
    private ProductionCostFlowView ytdFlow = new ProductionCostFlowView();

    /** 期末在制（总账口径）= balance(5001) + balance(5002) + balance(5101) */
    private BigDecimal wipGl = BigDecimal.ZERO;
    /** 期末在制（流水口径）= 材料 − 完工 + 归集 − 重估（分配在两个科目里互抵，见 D16） */
    private BigDecimal wipFlow = BigDecimal.ZERO;
    /** 差额 = 总账 − 流水（不为 0 说明账实不符，归因见 accounts[].cause） */
    private BigDecimal wipDiff = BigDecimal.ZERO;

    /** 在制差异分层（M126）：把 {@link #wipDiff} 拆成能指到具体笔数的几份，见设计文档 §4 D1/D2 */
    private ProductionCostWipDiffBreakdownView wipDiffBreakdown = new ProductionCostWipDiffBreakdownView();

    /** 重估三副本对账（M126）：流水 vs 凭证的双向未配对清单 */
    private ProductionCostRevaluationBreakdownView revaluationBreakdown =
            new ProductionCostRevaluationBreakdownView();

    /** 三科目对账（5001 / 5002 / 5101，顺序固定） */
    private List<ProductionCostAccountView> accounts = new ArrayList<>();

    /** 异常项 */
    private List<ProductionCostAnomalyView> anomalies = new ArrayList<>();

    public boolean isHasWarn() {
        return anomalies.stream().anyMatch(ProductionCostAnomalyView::isWarn);
    }
}
