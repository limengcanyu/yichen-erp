package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 增值税申报底稿（M147，设计见 {@code docs/vat-filing-design.md}）。
 *
 * <p>主表（账载口径，读 2221-01 / 2221-02）+ 附表（单据行口径，按税率分档）+ 未拆税历史行。
 * 主表与附表之间的差额 {@code docDiffOutput / docDiffInput} 并列展示、不抹平——差额本身就是
 * 「有凭证没走单据」或「走了单据没记账」的诊断信号（D1）。
 */
@Data
public class VatFilingView {

    /** 期间 yyyy-MM */
    private String period;
    /** 期间状态：CLOSED / OPEN / NONE（无期间记录）——只做提示，不阻止出数（D2） */
    private String periodStatus;

    /** 销项税额（2221-02 贷方发生） */
    private BigDecimal outputTax;
    /** 销项冲减（2221-02 借方发生，主要是销售退货） */
    private BigDecimal outputReverse;
    /** 销项净额 = 贷 − 借（D3，允许负数） */
    private BigDecimal outputNet;

    /** 进项税额（2221-01 借方发生） */
    private BigDecimal inputTax;
    /** 进项冲减（2221-01 贷方发生，主要是采购退货） */
    private BigDecimal inputReverse;
    /** 进项净额 = 借 − 贷 */
    private BigDecimal inputNet;

    /** 上期留抵（期初之前 2221 科目树的借方余额，正数=可抵） */
    private BigDecimal openingCredit;
    /** 本期应纳 = 销项净 − 进项净 − 上期留抵（负数表示留抵） */
    private BigDecimal payable;
    /** 期末留抵 = max(0, −payable) */
    private BigDecimal closingCredit;

    /** 销项：账载净额 − 附表单据税额（不一致时说明有手工调账） */
    private BigDecimal docDiffOutput;
    /** 进项：同上 */
    private BigDecimal docDiffInput;
    /** 两个差额是否都为 0（0.01 容差，坑 42） */
    private Boolean docConsistent;

    /** 分税率附表（销项 + 进项，按税率分档） */
    private java.util.List<VatRateRow> rows;
    /** 未拆税历史行（M144/M145 之前的含税单据，税额恒 0，只报金额与行数） */
    private java.util.List<VatHistoryRow> historyRows;
    /** 未拆税历史行金额合计（销售 + 采购） */
    private BigDecimal historyAmount;
    /** 未拆税历史行数合计 */
    private Integer historyCount;
}
