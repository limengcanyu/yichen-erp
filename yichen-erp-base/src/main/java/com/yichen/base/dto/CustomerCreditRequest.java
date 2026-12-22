package com.yichen.base.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 信用额度调整请求（M47）：只动三列，不碰账期（creditDays 属 M38，改它会影响 due_date 生成）
 */
@Data
public class CustomerCreditRequest {
    /** 信用额度，0 = 不控 */
    private BigDecimal creditLimit;
    /** 超额动作：WARN / BLOCK */
    private String creditCheck;
    /** 逾期阻断阈值（天），0 = 不按逾期阻断 */
    private Integer creditOverdueDays;
}
