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
