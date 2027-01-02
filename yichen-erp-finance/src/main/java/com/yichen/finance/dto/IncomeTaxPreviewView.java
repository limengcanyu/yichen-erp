package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 企业所得税季度预缴预览（M150）。
 *
 * <p>预览与落库共用一套取数：{@code yearProfit} 来自利润表（D1），{@code taxAmount} 与
 * {@code currentAmount} 由它推出。{@code skipped=true} 时 {@code id/docNo} 为空、只带原因——
 * 页面据此置灰计提按钮，而不是让用户点一次吃一个 {@code 10001}。
 */
@Data
public class IncomeTaxPreviewView {

    /** 季末月 yyyy-MM */
    private String period;
    /** 季度 yyyyQn */
    private String quarter;
    /** 预缴基准日 = min(季末月末, 今天) */
    private LocalDate asOfDate;

    /** 本年累计利润总额（取利润表「三、利润总额」，可为负） */
    private BigDecimal yearProfit;
    /** 税基 = max(0, yearProfit)：亏损不预缴（D3） */
    private BigDecimal taxableProfit;
    /** 适用税率（预览用传入值或最近一张单的快照，落库时随单保存） */
    private BigDecimal taxRate;
    /** 年累计应纳税额 */
    private BigDecimal taxAmount;
    /** 本年已预缴累计（有效预缴单合计） */
    private BigDecimal provisionedBefore;
    /** 本次应预缴 = taxAmount − provisionedBefore */
    private BigDecimal currentAmount;
    /** 2221-07 当前贷方余额（已计提未缴纳的部分） */
    private BigDecimal payableBalance;

    /** 本季度已有有效预缴单 */
    private Long existingDocId;
    private String existingDocNo;
    /** 预缴基准日所在期间是否已关账 */
    private boolean periodClosed;

    /** 无需预缴（亏损 / 已缴足 / 税基不足 1 分） */
    private boolean skipped;
    private String reason;
}
