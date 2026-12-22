package com.yichen.sales.dto;

import lombok.Data;

/**
 * 转单结果（M48）
 */
@Data
public class QuotationConvertResponse {
    private Long orderId;
    private String orderNo;
}
