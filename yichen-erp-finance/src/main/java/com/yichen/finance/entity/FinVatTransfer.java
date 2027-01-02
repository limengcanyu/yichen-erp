package com.yichen.finance.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 增值税月末结转单（M149，设计见 {@code docs/tax-payment-design.md}）。
 *
 * <p>2221-01 进项与 2221-02 销项是<b>年度累计</b>口径：每月销项记贷、进项记借，两者从不轧差。
 * 结果是真去银行缴税时账上没有科目能承接这笔支付——借 2221-02 会把 M147 申报底稿的销项净额
 * 直接冲小。本单把两者当月净额转入新科目 {@code 2221-06 应交增值税-未交增值税}：
 * 2221-01/02 保持年度累计不动（底稿靠它们），「未交」由 2221-06 承载。
 *
 * <p>金额取同期 M147 申报底稿（D4），不重算——两处各算一次必然分叉。结转是 {@code 2221%}
 * 科目树的<b>内部转移</b>，树内净额不变，所以底稿的「上期留抵」重算不受影响。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("fin_vat_transfer")
public class FinVatTransfer extends BaseEntity {

    /** 已结转（本期唯一有效单，见 DDL 部分唯一索引） */
    public static final String STATUS_POSTED = "POSTED";
    /** 已作废 */
    public static final String STATUS_REVERSED = "REVERSED";

    /** 期间 yyyy-MM */
    private String period;
    /** 结转日 = 期间月末（凭证日期；已关账则拒绝，不跨期落账） */
    private LocalDate asOfDate;

    /** 销项净额（底稿，贷 − 借） */
    private BigDecimal outputNet;
    /** 进项净额（底稿，借 − 贷） */
    private BigDecimal inputNet;
    /** 应纳 = outputNet − inputNet；负数表示留抵 */
    private BigDecimal payable;
    /** 记入 2221-06 的额度：正数贷方（未交），负数借方（留抵） */
    private BigDecimal creditAmount;

    private Long voucherId;
    private Long reversedVoucherId;
    /** 作废日期（操作当天），红冲凭证仍落原期间 */
    private LocalDate reversedDate;
}
