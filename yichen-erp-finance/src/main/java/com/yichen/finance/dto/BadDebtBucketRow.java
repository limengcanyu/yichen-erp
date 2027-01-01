package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 坏账准备预览的一档（M142）。
 *
 * <p>四档边界与 {@code AgingService.bucketIndex} 完全同源（D1）：含上界，30 落 0~30、31 落 31~60、
 * 90 落 61~90、91 落 90+。分档金额直接取账龄服务的汇总，本类不参与取数。
 */
@Data
public class BadDebtBucketRow {

    /** 档位键，与列名后缀一致：0_30 / 31_60 / 61_90 / OVER_90 */
    private String bucketKey;
    /** 中文名，页面直接用（不写死在前端） */
    private String bucketLabel;
    /** 本档未结应收金额 */
    private BigDecimal amount = BigDecimal.ZERO;
    /** 本档计提比例，0.01 = 1% */
    private BigDecimal rate = BigDecimal.ZERO;
    /** 本档计提额 = round(amount × rate, 2) */
    private BigDecimal provision = BigDecimal.ZERO;
}
