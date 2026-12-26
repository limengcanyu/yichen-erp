package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 材料成本差异分摊预览（M105）：<b>纯只读</b>，不落库、不出凭证。
 *
 * <p>四个取数 + 比率 + 预计结转额一次给全，用户在点「执行分摊」前就能核对：
 * 分母（期初 + 入库）对不对、比率是否符合当月产销情况、预计结转额与 1404 余额是否自洽。
 */
@Data
public class PriceDiffAllocPreview {

    private String period;
    private LocalDate fromDate;
    private LocalDate toDate;

    /** 1404 截至期末余额（借正贷负） */
    private BigDecimal diffBalance;
    /** 期初存货净额（1403+1405+1406+1408） */
    private BigDecimal openingStock;
    private BigDecimal stockDebit;
    private BigDecimal stockCredit;
    /** 可供成本 = openingStock + stockDebit */
    private BigDecimal availableStock;
    /** 已消耗比 = stockCredit / availableStock，clamp [0,1] */
    private BigDecimal allocRate;
    /** 预计结转额 = diffBalance × allocRate（带符号） */
    private BigDecimal allocAmount;
    /** 分摊后 1404 仍会留下的部分（在库价差） */
    private BigDecimal remainAmount;

    /** 本期是否已有关联分摊单（有则不能再结，只能先反做） */
    private Long existingAllocId;
    private String existingDocNo;

    /** 期间是否已关账：已关账时前端按钮禁用、后端拒绝 */
    private boolean closed;

    /** 口径说明：比率被 clamp、或可供成本 ≤ 0 时要在这里说清为什么不分摊 */
    private String note;
}
