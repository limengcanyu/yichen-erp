package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 生产成本流动的一段（M76）：本期一次、累计一次，结构相同。
 *
 * <p>字段全部是「金额 + 笔数」，没有比率 —— 比率在页面上由前端算，避免后端多一个会漂移的口径。
 */
@Data
public class ProductionCostFlowView {

    /** 材料投入（领料 − 退料），净额 */
    private BigDecimal materialAmount = BigDecimal.ZERO;
    private BigDecimal materialQty = BigDecimal.ZERO;
    private long materialCount;

    /** 退料入库（MES_IN 且 source_biz_no 非空）：冲减材料投入，单列给用户看 */
    private BigDecimal materialReturnAmount = BigDecimal.ZERO;
    private BigDecimal materialReturnQty = BigDecimal.ZERO;
    private long materialReturnCount;

    /** 完工转出（MES_IN 且 source_biz_no 为空） */
    private BigDecimal receiptAmount = BigDecimal.ZERO;
    private BigDecimal receiptQty = BigDecimal.ZERO;
    private long receiptCount;
    /** 其中材料/人工/制造费用三列全为 NULL 的笔数（MES 没推分项） */
    private long receiptUnsplitCount;

    /**
     * 完工里的「材料部分」（M86 D8）：无分项/偏斜数据按整额算材料，与 poster 的记账规则同构。
     * 5001 的应记额从这个数算（材料投入 − 完工材料部分），不再用完工总额。
     */
    private BigDecimal receiptMaterialAmount = BigDecimal.ZERO;
    /**
     * 完工里的「工费部分」= 完工总额 − 材料部分（M86 D8）。这个数与 5002 的重估一起构成 5002 的贷方。
     */
    private BigDecimal receiptFeeAmount = BigDecimal.ZERO;
    /** 完工里「带有效材料分项」的金额（M86）：与 {@link #receiptAmount} 相除就是拆行覆盖率 */
    private BigDecimal receiptSplitAmount = BigDecimal.ZERO;

    /** 工费归集（归集单 POSTED 的明细合计） */
    private BigDecimal collectedAmount = BigDecimal.ZERO;
    private long collectedCount;

    /** 制造费用分配（分配批次 APPLIED 的合计） */
    private BigDecimal allocatedAmount = BigDecimal.ZERO;
    private long allocatedCount;

    /** 成本重估差额（COST_ADJ 流水的 cost_amount 合计；正数 = 把成本调高） */
    private BigDecimal revaluationAmount = BigDecimal.ZERO;
    private long revaluationCount;
}
