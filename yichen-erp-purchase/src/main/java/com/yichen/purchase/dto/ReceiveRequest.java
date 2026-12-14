package com.yichen.purchase.dto;

import lombok.Data;

import java.time.LocalDate;
import java.util.List;

/**
 * 采购入库单请求 DTO
 */
@Data
public class ReceiveRequest {
    private Long orderId;
    private Long warehouseId;
    private LocalDate receiveDate;
    private String remark;
    /** 入库明细：orderItemId + quantity（可部分入库） */
    private List<Item> items;

    @Data
    public static class Item {
        private Long orderItemId;
        private java.math.BigDecimal quantity;
        private String remark;
    }
}
