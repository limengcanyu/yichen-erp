package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 单据级缺口对账结果（M57，见 {@code docs/voucher-gap-reconcile-design.md}）。
 *
 * <p>回答估值页那句「不平 896.2」的下一步：<b>是哪几张单</b>。
 * 只读、不自动补账、不自动回滚库存（D7）。
 */
@Data
public class VoucherGapResponse {

    private LocalDate asOf;

    /** 指定族过滤时为该族码，否则为 null（全族） */
    private String family;

    /** 缺口明细（只含非 MATCHED，除非 MATCHED 被显式要求） */
    private List<VoucherGapRow> rows;

    /** 分档汇总：全量算，不随明细截断变化 */
    private List<VoucherGapBucket> buckets;

    /** 参与的（族, 单号）对数，含一致与不一致 */
    private long docCount;
    private long matchedCount;
    private long mismatchedCount;

    /**
     * 缺口合计 = Σ(总账 − 库存)，<b>与 {@link #bookedVariance} 同向</b>。
     *
     * <p>两者相差超过 1 分钱即抛 10005：汇总表与单据清单必须互相证明（D6）。
     */
    private BigDecimal gapAmount;

    /** 估值表算出的真正差异（1405 余额 − 期初 1405 − 已记账金额）；<b>按族过滤时为 null</b>（无可比对象） */
    private BigDecimal bookedVariance;

    /** {@code |gapAmount − bookedVariance| ≤ 0.01}；按族过滤时恒为 false */
    private boolean reconciled;

    /** 明细被 limit 截断（汇总仍是全量） */
    private boolean truncated;

    private String note;
}
