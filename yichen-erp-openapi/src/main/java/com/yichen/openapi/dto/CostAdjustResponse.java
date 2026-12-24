package com.yichen.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 产成品成本重估结果（M22-B） */
@Data
public class CostAdjustResponse {
    /** 成本调整单号（SKIPPED 也有单号，便于回答「为什么没改金额」）；多批入库时是其中第一张 */
    private String docNo;
    /** 多批入库按数量分摊时的全部调整单号（逗号分隔）；单批时与 docNo 相同 */
    private String docNos;
    private String workOrderNo;
    /** ADJUSTED 已重估 / SKIPPED 差额过小未动账 */
    private String status;
    /** 原入库数量（新单价的分母） */
    private BigDecimal quantity;
    /** 重估时的在手量（差额的乘数） */
    private BigDecimal revaluedQty;
    private BigDecimal oldPrice;
    private BigDecimal newPrice;
    private BigDecimal oldAmount;
    private BigDecimal newAmount;
    /** 在手金额差额，可正可负（只调还在手的部分） */
    private BigDecimal diffAmount;
    /** 本单已离开库存的数量（入库量 − 在手量） */
    private BigDecimal realizedQty;
    /** 已实现差额（进 6401 主营业务成本，不改历史出库） */
    private BigDecimal realizedDiffAmount;
    /** 目标总成本（材料 + 人工 + 制造费用） */
    private BigDecimal targetAmount;
    /** 明细：材料 / 人工 / 制造费用（仅留痕，可能为空） */
    private BigDecimal materialCostAmount;
    private BigDecimal laborCostAmount;
    private BigDecimal overheadCostAmount;
    /** 调整后该台账行的结存数量 */
    private BigDecimal balanceQty;
    /** true 表示差额 < 0.01 未动账 */
    private boolean skipped;
    /** 跳过原因 */
    private String skippedReason;
    /** true 表示命中了同幂等键的历史结果 */
    private boolean idempotent;
}
