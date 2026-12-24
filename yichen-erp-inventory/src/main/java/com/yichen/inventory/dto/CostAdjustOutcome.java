package com.yichen.inventory.dto;

import lombok.Builder;
import lombok.Value;

import java.math.BigDecimal;

/**
 * 成本重估的业务结果（M22-B）：单据 + 金额，开放平台据此组响应。
 */
@Value
@Builder
public class CostAdjustOutcome {
    /** 单据状态：ADJUSTED 已重估 / SKIPPED 差额过小未动账 */
    String status;
    String docNo;
    /** 多批入库分摊时会产生多张调整单，这里给出全部单号（逗号分隔）；单批时与 docNo 相同 */
    String docNos;
    String workOrderNo;
    Long materialId;
    Long warehouseId;
    String batchNo;
    /** 原入库数量（新单价的分母） */
    BigDecimal quantity;
    /** 重估时的在手量 */
    BigDecimal revaluedQty;
    /** 本单已离开库存的数量（入库量 − 在手量） */
    BigDecimal realizedQty;
    /** 已实现差异（进销售成本，不改历史出库） */
    BigDecimal realizedDiffAmount;
    /** 目标总成本（材料 + 人工 + 制造费用） */
    BigDecimal targetAmount;
    /** 材料 / 人工 / 制造费用明细（仅留痕，可能为空） */
    BigDecimal materialCostAmount;
    BigDecimal laborCostAmount;
    BigDecimal overheadCostAmount;
    BigDecimal oldPrice;
    BigDecimal newPrice;
    BigDecimal oldAmount;
    BigDecimal newAmount;
    BigDecimal diffAmount;
    BigDecimal balanceQty;
    String skippedReason;

    public boolean skipped() {
        return "SKIPPED".equals(status);
    }
}
