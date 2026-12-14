package com.yichen.inventory.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 盘点单创建请求：只填实盘数量，账面数量由后端快照
 */
@Data
public class CheckRequest {

    private Long warehouseId;
    private LocalDate checkDate;
    private List<Item> items;

    @Data
    public static class Item {
        private Long materialId;
        private BigDecimal realQty;
        private String remark;
    }
}
