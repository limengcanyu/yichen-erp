package com.yichen.purchase.dto;

import lombok.Data;

import java.time.LocalDate;

/**
 * 采购报价转单请求（M49）：只允许覆盖订单日期与备注。
 *
 * <p>明细一律从报价单继承，任何调整都应在生成的**订单草稿**上做——
 * 否则「报价单是快照」这个前提就不成立了（设计 §9 Q10）。</p>
 */
@Data
public class QuotationConvertRequest {
    /** 订单日期；空 = 今天 */
    private LocalDate orderDate;
    private String remark;
}
