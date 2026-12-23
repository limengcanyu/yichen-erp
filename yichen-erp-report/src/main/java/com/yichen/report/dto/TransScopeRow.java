package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 记账范围自检的一行：某个库存流水类型在区间内的发生情况（M56）。
 */
@Data
public class TransScopeRow {

    private String transType;

    /** 中文名；未登记类型为 null（页面显示原码，不隐藏） */
    private String transTypeName;

    /** BOOKED / NEUTRAL / UNBOOKED（未登记类型一律 UNBOOKED） */
    private String scope;

    /** 是否已登记过记账口径 */
    private boolean registered;

    private Long lineCount;

    private BigDecimal qty;

    /** 带符号金额合计（入 +、出 −、调金额按原符号） */
    private BigDecimal amount;
}
