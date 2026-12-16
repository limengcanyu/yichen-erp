package com.yichen.purchase.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/**
 * 请购单转采购订单请求：支持部分转单（只转行的剩余量中的一部分）。
 *
 * <p>不传 {@code items} 表示「各行剩余量全转」，与旧行为一致（兼容只传 {@code ?supplierId=} 的老调用）。
 */
@Data
public class RequisitionConvertRequest {

    /** 转给哪个供应商（convert-auto 时忽略，按物料默认供应商分组） */
    private Long supplierId;

    /** 本次要转的行与数量；为空表示全部剩余量 */
    private List<Line> items;

    @Data
    public static class Line {
        /** 请购明细行 id */
        private Long itemId;

        /** 本次转数量，必须 > 0 且不超过该行剩余量 */
        private BigDecimal quantity;
    }
}
