package com.yichen.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 某物料的采购在途（MES 算建议采购量用）：已审核未收货的 PO 量 + 未转单的 PR 量。
 *
 * <p>已到货的部分不进这里——入库后已计入结存，重复计会让缺口凭空变小。
 */
@Data
public class PurchaseInTransitView {

    private Long materialId;

    /** 已审核采购订单中未收货的数量（quantity - received_qty） */
    private BigDecimal purchaseOrderQty;

    /** 未转单请购单（待审批/已审批）的数量 */
    private BigDecimal requisitionQty;

    /** 合计在途 = 上两项相加 */
    private BigDecimal inTransitQty;

    /** 涉及的采购订单张数 */
    private Integer openOrderCount;
}
