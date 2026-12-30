package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * 重估三副本对账（M126，见 {@code docs/wip-diff-attribution-design.md} §4 D2）。
 *
 * <p>同一笔完工成本重估会同时落在三个地方：库存流水（{@code COST_ADJ} / {@code COST_REALIZED}）、
 * 成本调整单（{@code inv_cost_adjust}）、会计凭证（{@code COST_ADJUST}）。三者的口径不同：
 * 调整单把「在库差额」记 {@code diff_amount}、「已实现差额」记 {@code realized_diff_amount}，
 * 而流水只写一条金额载体 —— 直接比总量永远不等，所以这里给的是
 * <b>「流水 vs 凭证」双向未配对清单</b>（按金额容差配平），不是三个总量的差。
 */
@Data
public class ProductionCostRevaluationBreakdownView {

    /** 流水口径：{@code COST_ADJ + COST_REALIZED} 里挂在完工流水（{@code MES_IN + MES_WORK_ORDER}）上的净额 */
    private BigDecimal flowAmount = BigDecimal.ZERO;
    private long flowCount;

    /** 凭证口径：{@code COST_ADJUST} 的 5002 净额（贷 − 借） */
    private BigDecimal voucherAmount = BigDecimal.ZERO;
    private long voucherCount;

    /** 差 = 凭证 − 流水（正数 = 凭证多记贷方，与 {@code wipDiffBreakdown.revaluationVoucherGap} 同一个数） */
    private BigDecimal voucherFlowGap = BigDecimal.ZERO;

    /** {@code COST_ADJUST} 里记到 5001 的借方（M86 前旧口径） */
    private BigDecimal subjectLegacyAmount = BigDecimal.ZERO;

    /** 配平后仍未配对的流水笔数与金额 */
    private long unpairedFlowCount;
    private BigDecimal unpairedFlowAmount = BigDecimal.ZERO;
    /** 未配对流水里落在「灌库批次」的笔数（详见 {@link ProductionCostRevalPairRow#isBulk()}） */
    private long bulkFlowCount;

    /** 配平后仍未配对的凭证笔数与金额 */
    private long unpairedVoucherCount;
    private BigDecimal unpairedVoucherAmount = BigDecimal.ZERO;
    /** 未配对凭证里落在「灌库批次」的笔数 */
    private long bulkVoucherCount;

    /** 未配对流水明细（金额绝对值最大的前 50 笔，按绝对值降序） */
    private List<ProductionCostRevalPairRow> unpairedFlow = new ArrayList<>();
    /** 未配对凭证明细（同上） */
    private List<ProductionCostRevalPairRow> unpairedVoucher = new ArrayList<>();
}
