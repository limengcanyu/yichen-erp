package com.yichen.finance.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 税款缴纳单（M149，设计见 {@code docs/tax-payment-design.md}）。
 *
 * <p>一条凭证：借 {@code 2221-06 未交增值税}（增值税部分）+ 借 {@code 2221-03/04/05}（附加三项）
 * / 贷 {@code 1001|1002}（按缴款方式分流）。四项金额一律<b>按科目余额驱动</b>，本次金额不得超过
 * 该科目当前贷方余额（D5）——计提回答「该提多少」，缴纳回答「实际付出去多少」，两者本来可以不
 * 一一对应（分次缴、跨期缴、只缴附加税）。
 *
 * <p>同期间允许多次缴纳（分次缴款是常态），所以<b>不设期间唯一索引</b>；超额由余额校验挡住，
 * 并发由 {@code requireUpdated} 与凭证幂等兜住（坑 52）。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("fin_tax_payment")
public class FinTaxPayment extends BaseEntity {

    /** 已缴纳 */
    public static final String STATUS_POSTED = "POSTED";
    /** 已作废 */
    public static final String STATUS_REVERSED = "REVERSED";

    /** 缴款方式：现金（借/贷 1001） */
    public static final String METHOD_CASH = "CASH";
    /** 缴款方式：银行（借/贷 1002） */
    public static final String METHOD_BANK = "BANK";

    /** 所属期间 yyyy-MM（页面归类用） */
    private String period;
    /** 缴款日期 = 凭证日期（可与期间不同：次月缴上月是常态） */
    private LocalDate payDate;
    /** CASH / BANK */
    private String payMethod;

    /** 增值税部分，冲 2221-06 */
    private BigDecimal vatAmount;
    /** 城建税，冲 2221-03 */
    private BigDecimal cityTax;
    /** 教育费附加，冲 2221-04 */
    private BigDecimal eduTax;
    /** 地方教育附加，冲 2221-05 */
    private BigDecimal localEduTax;
    /** 企业所得税部分（M150 加），冲 2221-07；与增值税/附加同列一张缴纳单（D7） */
    private BigDecimal incomeTaxAmount;

    /** 五项之和 */
    private BigDecimal totalAmount;

    private Long voucherId;
    private Long reversedVoucherId;
    /** 作废日期（操作当天） */
    private LocalDate reversedDate;
}
