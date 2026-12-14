package com.yichen.sales.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 销售出库单请求 DTO
 */
@Data
public class DeliveryRequest {
    private Long orderId;
    private Long warehouseId;
    private LocalDate deliveryDate;
    private String remark;
    /** 出库明细：orderItemId + quantity（可部分出库） */
    private List<Item> items;

    @Data
    public static class Item {
        private Long orderItemId;
        private BigDecimal quantity;
        private String remark;
    }
}
