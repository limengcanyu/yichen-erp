package com.yichen.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 采购申请执行进度（MES 页面回查用）：PR 状态 → 转出的 PO → 已入库量。
 *
 * <p>只读快照，状态以 ERP 为权威；查不到（被删或跨租户）时 status = MISSING。
 */
@Data
public class RequisitionProgressView {

    private String docNo;

    /** DRAFT / SUBMITTED / APPROVED / REJECTED / CONVERTED / CLOSED / MISSING */
    private String status;

    /** 转出的采购订单号，未转单为 null */
    private String orderNo;

    private String orderStatus;

    /** 请购数量合计（PR 全部行） */
    private BigDecimal requestedQty;

    /** 已转采购订单数量合计（部分转单时小于请购量） */
    private BigDecimal convertedQty;

    /** 还未下采购的数量（requestedQty - convertedQty） */
    private BigDecimal remainingQty;

    /** 已入库数量（对应 PO 中同物料行的 received_qty 合计） */
    private BigDecimal receivedQty;

    private Boolean closed;

    // ---------- 审批链（M31）：状态权威在 ERP，MES 现查不落库 ----------

    /**
     * 审批链状态：NONE / RUNNING / APPROVED / REJECTED / CANCELLED。
     *
     * <p><b>NONE 不等于通过</b>：从未起过流程、流程被作废连带取消、审批模块未安装都是 NONE；
     * 它与「无匹配规则、单据停 SUBMITTED 等人点通过」（M30 C3 v2）在单据状态上无法区分，
     * 所以必须单独给字段，调用方不要把它读成「已审批」。
     */
    private String approvalStatus;

    /** 命中的规则名快照（规则改名/删除后仍可读） */
    private String ruleName;

    /** 当前步号（审批中 = 待审步；已结束 = 落地步号） */
    private Integer currentStep;

    private Integer totalSteps;

    /** 驳回意见原文（仅 approvalStatus = REJECTED 时有值） */
    private String rejectReason;
}
