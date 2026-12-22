package com.yichen.sales.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 「可退出库行」视图（M44）：新建退货单时挑行用
 *
 * <p>口径：该行所属出库单已审核，且 {@code quantity − returned_qty > 0}。
 * 服务端只回可退行，前端不自己算。</p>
 */
@Data
public class SalesReturnableLineView {

    private Long deliveryItemId;
    private Long deliveryId;
    private String deliveryDocNo;
    private Long customerId;
    private Long warehouseId;
    private Long orderItemId;
    private Long materialId;
    private String materialCode;
    private String materialName;
    private String batchNo;
    /** 出库数量 / 已退数量 / 可退数量 */
    private BigDecimal outboundQty;
    private BigDecimal returnedQty;
    private BigDecimal returnableQty;
    /** 原出库售价（退货单价，不可改） */
    private BigDecimal price;
}
