package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 发票明细行请求（按入库行开票） */
@Data
public class InvoiceItemRequest {
    private Long receiveItemId;
    private BigDecimal quantity;
    /** 省略时取入库行单价 */
    private BigDecimal price;
}
