package com.yichen.sales.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDate;
import java.util.List;

/**
 * 销售订单请求 DTO（含明细）
 */
@Data
public class SalesOrderRequest {
    private Long customerId;
    private LocalDate orderDate;
    /** 账期天数，留空用客户账期（M38） */
    private Integer paymentDays;
    private String remark;
    private List<Item> items;

    @Data
    public static class Item {
        private Long materialId;
        private BigDecimal quantity;
        private BigDecimal price;
        /** 行交货期：空 = 取订单日期（MRP 的需求日） */
        private LocalDate deliveryDate;
        private String remark;
    }
}
