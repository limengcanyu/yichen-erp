package com.yichen.report.dto;

import lombok.Data;

import java.time.LocalDate;
import java.util.List;

/**
 * 存货缺口单据重记账请求（M131，设计见 {@code docs/stock-gap-rebook-design.md} §4 D2）。
 *
 * <p>{@code docNos} 为空 = 所有可修项（{@code MISSING} / {@code VOIDED}）；点名时只处理点到的，
 * 语义与 M129 的 {@code repair-flows} 一致：先在台账上看清楚，再按单号精确执行。</p>
 */
@Data
public class StockGapRebookRequest {

    /** 截止日（与缺口台账同一个 as-of 口径），为空取昨天 */
    private LocalDate asOf;

    /** 指定单号，为空表示全部可修项 */
    private List<String> docNos;
}
