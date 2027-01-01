package com.yichen.purchase.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 「可退入库行」视图（M43）：新建退货单时挑行用
 *
 * <p>口径：该行所属入库单已审核，且 quantity - returned_qty > 0。
 * 服务端只回可退行，前端不自己算。</p>
 */
@Data
public class ReturnableLineView {
    private Long receiveItemId;
    private Long receiveId;
    private String receiveDocNo;
    private Long supplierId;
    private Long warehouseId;
    private Long materialId;
    private String materialCode;
    private String materialName;
    private String batchNo;
    /** 入库数量 / 已退数量 / 可退数量 */
    private BigDecimal receivedQty;
    private BigDecimal returnedQty;
    private BigDecimal returnableQty;
    /** 原入库单价（退货单价，不可改）——含税单价 */
    private BigDecimal price;

    /**
     * 原入库行税率（M144）：退货按它冲进项税，页面也显示它。
     * <p>null = V108 之前入库的老行（未拆分），读取侧按 0 处理。</p>
     */
    private BigDecimal taxRate;
}
