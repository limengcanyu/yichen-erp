package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 成本类科目的「应记 vs 实记」对账行（M76，D7/D8）。
 *
 * <p>{@code shouldAmount} 是按流水累计算出来「这个科目应该有的净额」，
 * {@code actualAmount} 是总账按科目方向的正数余额（与 M74 明细账同口径），
 * {@code cause} 在差额为 0 时为空。
 */
@Data
public class ProductionCostAccountView {

    private String subjectCode;
    private String subjectName;
    /** 应记净额（借−贷的正数化口径由 {@code direction} 决定） */
    private BigDecimal shouldAmount = BigDecimal.ZERO;
    /** 实记余额（总账，按科目方向的正数） */
    private BigDecimal actualAmount = BigDecimal.ZERO;
    /**
     * 已订正净额（M86）：{@code PROD_SPLIT_FIX} 凭证里本行的「借 − 贷」，带符号、与 {@code actualAmount} 同口径。
     *
     * <p>5001 行是正数（订正借记它）、5002 行是负数。它参与差额计算：
     * {@code diff = actual − should − adjustAmount}，这样订正前后差额逐分不变——
     * 订正只改 {@code actual}，不改诊断结论。
     */
    private BigDecimal adjustAmount = BigDecimal.ZERO;
    /** 差额 = 实记 − 应记 − 已订正 */
    private BigDecimal diff = BigDecimal.ZERO;
    /** 归因（差额为 0 时为空） */
    private String cause;
    /** 借方科目 = true（5001/5002/5101 都是借增），页面据此决定方向标签 */
    private boolean debitSide = true;

    /** 凭证侧借/贷发生额（排除期末结转）：差额的「证据」，让用户能判断是流水少了还是凭证多了 */
    private BigDecimal voucherDebit = BigDecimal.ZERO;
    private BigDecimal voucherCredit = BigDecimal.ZERO;
}
