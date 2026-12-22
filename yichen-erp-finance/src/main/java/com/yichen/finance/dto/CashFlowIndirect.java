package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 现金流量表——间接法（净利润调节表）。
 * <p>
 * 核心口径（见 docs/cash-flow-indirect-design.md §2 D1）：
 * <pre>
 *   经营活动净额 = 净利润 + Σ(经营类、非现金、非损益科目的 贷−借)
 * </pre>
 * 该式由「凭证借贷恒等 + 净利润定义 + 投资筹资净额与对方科目反号」三项推出，
 * 不依赖任何倒挤——所以 {@link #diff} 有真实的校验含义。
 * <p>
 * 与直接法的关系：同一接口的两段结果，{@link #operatingNet} 必须等于直接法的经营活动净额，
 * 不等即说明有科目归类问题，照实返回 {@link #diff} 与 {@link #otherDetail}。
 */
@Data
public class CashFlowIndirect {
    private LocalDate from;
    private LocalDate to;
    /** 固定 8 行（7 个调节行 + 1 个小计行），见 design §4 */
    private List<CashFlowIndirectRow> rows;

    /** 起点：净利润（M51 口径，已排除 PERIOD_CLOSING 结转凭证） */
    private BigDecimal netProfit;
    /** 终点：间接法推出的经营活动现金流量净额 */
    private BigDecimal operatingNet;
    /** 对照：直接法经营活动净额 */
    private BigDecimal directOperatingNet;
    /** operatingNet − directOperatingNet，容差 0.01 内视为自洽 */
    private BigDecimal diff;
    private Boolean reconciled;
    /** 「其他经营性项目」行的科目级明细 */
    private List<SubjectChange> otherDetail;
}
