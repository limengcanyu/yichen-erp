package com.yichen.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 产成品成本重估结果（M22-B） */
@Data
public class CostAdjustResponse {
    /** 成本调整单号（SKIPPED 也有单号，便于回答「为什么没改金额」） */
    private String docNo;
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
    /** 在手金额差额，可正可负 */
    private BigDecimal diffAmount;
    /** 调整后该台账行的结存数量 */
    private BigDecimal balanceQty;
    /** true 表示差额 < 0.01 未动账 */
    private boolean skipped;
    /** 跳过原因 */
    private String skippedReason;
    /** true 表示命中了同幂等键的历史结果 */
    private boolean idempotent;
}
