package com.yichen.common.spi;

import java.math.BigDecimal;

/**
 * 采购入库单行（供财务侧开票校验使用，M12-K-B）。
 *
 * @param receiveItemId 入库单行 id
 * @param orderItemId   来源采购订单行 id
 * @param materialId    物料
 * @param quantity      入库数量
 * @param price         入库单价
 * @param invoicedQty   已被已开票发票占用的数量
 */
public record ReceiveLine(Long receiveItemId, Long orderItemId, Long materialId,
                          BigDecimal quantity, BigDecimal price, BigDecimal invoicedQty) {

    /** 剩余可开票数量 */
    public BigDecimal openQty() {
        BigDecimal total = quantity == null ? BigDecimal.ZERO : quantity;
        BigDecimal used = invoicedQty == null ? BigDecimal.ZERO : invoicedQty;
        return total.subtract(used);
    }
}
