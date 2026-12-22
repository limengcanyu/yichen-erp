package com.yichen.purchase.dto;

import lombok.Data;

/**
 * 采购报价转单结果（M49）
 */
@Data
public class QuotationConvertResponse {
    private Long orderId;
    private String orderNo;
}
