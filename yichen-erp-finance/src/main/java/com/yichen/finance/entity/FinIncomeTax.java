package com.yichen.finance.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 企业所得税季度预缴单（M150，设计见 {@code docs/income-tax-design.md}）。
 *
 * <p>{@code 6801 所得税费用} 从 V59 起就是「空格子」：利润表模板有「减：所得税费用」行、
 * 净利润也按「利润总额 − 所得税费用」算，但全库没有一条 6801 分录——报表位置留着，没人往里记账。
 * 本单补这条链：季度预缴按<b>本年累计</b>利润总额 × 税率算出年累计应纳税额，
 * 减去本年已预缴，差额就是本次该预缴的钱。
 *
 * <p>为什么按累计而不是按本季利润：税局季度预缴就是累计口径（Q2 申报的是 1~6 月累计应纳），
 * 按本季算会在第二季度把第一季利润重复计一遍（D4，反向验证 R1 靠这一点锁死）。
 *
 * <p>缴纳不在这张单上：复用 M149 的 {@code fin_tax_payment} 第五项（D7）。
 * 两个缴纳入口会让「本期已缴多少」出现两个数（坑 62）。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("fin_income_tax")
public class FinIncomeTax extends BaseEntity {

    /** 已预缴（本季度唯一有效单，见 DDL 部分唯一索引） */
    public static final String STATUS_POSTED = "POSTED";
    /** 已作废 */
    public static final String STATUS_REVERSED = "REVERSED";

    /** 季末月 yyyy-MM（03/06/09/12），页面归类用 */
    private String period;
    /** 季度 yyyyQn（2027Q1），唯一键用它 */
    private String quarter;
    /** 预缴基准日 = min(季末月末, 今天)：月中预缴不写未来凭证（与 M148 D8 同源） */
    private LocalDate asOfDate;

    /** 本年累计利润总额，取利润表「三、利润总额」（D1：不重算） */
    private BigDecimal yearProfit;
    /** 税率快照（默认 0.25，小微可改，D5） */
    private BigDecimal taxRate;
    /** 年累计应纳税额 = max(0, yearProfit) × taxRate（D3：亏损不预缴） */
    private BigDecimal taxAmount;
    /** 本年已预缴累计（有效预缴单合计，D4） */
    private BigDecimal provisionedBefore;
    /** 本次应预缴 = taxAmount − provisionedBefore */
    private BigDecimal currentAmount;

    private Long voucherId;
    private Long reversedVoucherId;
    /** 作废日期（操作当天），红冲凭证仍落原期间 */
    private LocalDate reversedDate;
}
