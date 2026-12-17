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
        /** 入库批次（M16，可空：空则落 DEFAULT 桶，不启用批次管理的物料照旧） */
        private String batchNo;
        private String remark;
    }
}
