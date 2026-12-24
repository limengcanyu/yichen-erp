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
        /** 出库批次（M16-B）：空 = 按 DEFAULT 优先 → 建账最早自动分配（FIFO） */
        private String batchNo;
        /** 序列号清单（M65）：逗号/换行分隔，仅 tracking=SERIAL 的物料使用，个数必须等于 quantity */
        private String serialNos;
        private BigDecimal quantity;
        private String remark;
    }
}
