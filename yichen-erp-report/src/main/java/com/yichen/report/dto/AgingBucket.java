package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 一个库龄档位的汇总（M72）。
 *
 * <p>{@code qty} / {@code amount} 是「该档内的数量与金额」，同一行的数量会被拆到它落在的多个档里；
 * {@code rowCount} 是「在该档有量的行数」，一行跨档时会在多档各计一次——**六档 {@code rowCount}
 * 之和 ≥ 明细行数，不守恒**（设计 D8）。守恒的是 {@code qty} 与 {@code amount}。</p>
 */
@Data
public class AgingBucket {
    private String bucket;
    private BigDecimal qty = BigDecimal.ZERO;
    private BigDecimal amount = BigDecimal.ZERO;
    private long rowCount;
}
