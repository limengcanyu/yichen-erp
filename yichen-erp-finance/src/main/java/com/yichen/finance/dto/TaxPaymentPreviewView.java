package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 税款缴纳预览（M149，只读）：回答「这一刻各科目还挂着多少、本期已经缴了多少」。
 *
 * <p>四个 {@code xxxBalance} 都是<b>贷方净额</b>（贷 − 借），正数表示还挂着未交；负数说明
 * 缴过头或走了反向业务（页面要标出来，不能当 0 显示）。
 */
@Data
public class TaxPaymentPreviewView {

    private String period;

    /** 增值税未交（2221-06）余额 */
    private BigDecimal vatBalance;
    /** 城建税（2221-03）余额 */
    private BigDecimal cityBalance;
    /** 教育费附加（2221-04）余额 */
    private BigDecimal eduBalance;
    /** 地方教育附加（2221-05）余额 */
    private BigDecimal localEduBalance;
    /** 企业所得税（2221-07）余额，M150 加 */
    private BigDecimal incomeTaxBalance;

    /** 五个余额之和（正数部分），页面「本次最多可缴」 */
    private BigDecimal availableTotal;

    /** 本期已缴（POSTED 缴纳单合计） */
    private BigDecimal paidVat;
    private BigDecimal paidCity;
    private BigDecimal paidEdu;
    private BigDecimal paidLocalEdu;
    private BigDecimal paidIncomeTax;
    private BigDecimal paidTotal;

    /** 本期结转单号（空 = 还没结转，增值税部分会是 0，页面要提示先结转） */
    private String transferDocNo;
    private boolean transferred;
    /** 底稿应纳额（正数部分），用于提示「该结转多少」 */
    private BigDecimal payableFromFiling;

    private boolean periodClosed;
}
