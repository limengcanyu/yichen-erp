package com.yichen.inventory.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 调拨单创建请求
 */
@Data
public class TransferRequest {

    private Long fromWarehouseId;
    private Long toWarehouseId;
    private LocalDate transferDate;
    private List<Item> items;

    @Data
    public static class Item {
        private Long materialId;
        private BigDecimal quantity;
        private String remark;
    }
}
