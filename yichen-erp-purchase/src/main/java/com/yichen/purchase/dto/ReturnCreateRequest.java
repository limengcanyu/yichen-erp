package com.yichen.purchase.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 采购退货单请求 DTO（M43）
 *
 * <p>行只收「来源入库行 + 数量」：价格与批次由服务端从入库行继承，
 * 前端传 price 会被忽略——退货必须原价退（设计 §5-Q5）。</p>
 */
@Data
public class ReturnCreateRequest {
    private Long supplierId;
    private Long warehouseId;
    private LocalDate returnDate;
    /** QUALITY / OVER_DELIVERY / WRONG_ITEM / PRICE / OTHER */
    private String returnReason;
    private String remark;
    private List<Item> items;

    @Data
    public static class Item {
        private Long receiveItemId;
        private BigDecimal quantity;
        /** 本次要退的序列号（M65）：逗号/换行分隔，仅 tracking=SERIAL 的物料使用，个数必须等于 quantity */
        private String serialNos;
        private String remark;
    }
}
