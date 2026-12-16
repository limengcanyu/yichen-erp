package com.yichen.purchase.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 采购订单请求 DTO（含明细）
 */
@Data
public class PurchaseOrderRequest {
    private Long supplierId;
    private LocalDate orderDate;
    private String remark;
    private List<Item> items;

    @Data
    public static class Item {
        private Long materialId;
        private BigDecimal quantity;
        private BigDecimal price;
        /** 行交期（可空，留空按物料采购提前期推算） */
        private LocalDate deliveryDate;
        private String remark;
    }
}
