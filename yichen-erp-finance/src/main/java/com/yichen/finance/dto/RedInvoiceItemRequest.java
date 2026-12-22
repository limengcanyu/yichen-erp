package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 红字发票明细行请求：只允许改数量与金额，物料/单价/入库行 id 从原行继承 */
@Data
public class RedInvoiceItemRequest {
    /** 必填：原发票的明细行 id */
    private Long originalItemId;
    /** 可空：缺省取原行数量 */
    private BigDecimal quantity;
    /** 可空：缺省按「数量 × 原行单价」计算 */
    private BigDecimal amount;
}
