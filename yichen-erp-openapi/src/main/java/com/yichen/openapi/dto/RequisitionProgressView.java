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
}
