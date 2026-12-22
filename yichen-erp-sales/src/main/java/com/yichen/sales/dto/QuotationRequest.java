package com.yichen.sales.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 销售报价单请求 DTO（含明细，M48）。
 */
@Data
public class QuotationRequest {
    private Long customerId;
    private LocalDate quotationDate;
    /** 有效期至；空 = 长期有效 */
    private LocalDate validUntil;
    /** 账期天数；空 = 用客户账期（转单时继承） */
    private Integer paymentDays;
    private String remark;
    private List<Item> items;

    @Data
    public static class Item {
        private Long materialId;
        private BigDecimal quantity;
        /** 标准单价（报价原价） */
        private BigDecimal price;
        /** 行折扣率 0~100；空 = 0 */
        private BigDecimal discountRate;
        /** 预计交期；空 = 取报价日期 */
        private LocalDate deliveryDate;
        private String remark;
    }
}
