package com.yichen.sales.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 销售退货单请求 DTO（M44）
 *
 * <p>行只收「来源出库行 + 数量」：售价与批次由服务端从出库行继承，
 * 前端传 price 会被忽略——退货必须原价退（设计 §5①）。</p>
 */
@Data
public class SalesReturnCreateRequest {

    /** 来源销售出库单（必填，一张退货单只挂一张出库单） */
    private Long deliveryId;
    /** 可选：传了就必须与来源出库单一致（跨客户/跨仓退货要拆单） */
    private Long customerId;
    /** 可选：传了就必须等于来源出库单的出库仓 */
    private Long warehouseId;
    private LocalDate returnDate;
    /** QUALITY / WRONG_ITEM / OVER_DELIVERY / PRICE / OTHER */
    private String returnReason;
    private String remark;
    private List<Item> items;

    @Data
    public static class Item {
        private Long deliveryItemId;
        /** 本次要退的序列号（M65）：逗号/换行分隔，仅 tracking=SERIAL 的物料使用，个数必须等于 quantity */
        private String serialNos;
        private BigDecimal quantity;
        private String remark;
    }
}
