package com.yichen.finance.dto;

import com.yichen.finance.entity.FinBankStatementLine;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 余额调节表（M81）。四类未达 + 双余额 + 两个差，口径见 docs/bank-reconciliation-design.md §5.4。
 *
 * <p><b>{@code diff} 的符号有推导</b>：{@code diff = adjustedBank - bookBalance + openingDiff}，
 * 期初一致时期望 0。写成减 openingDiff 会让「期初差 10 元」的账套恒报 −20（T21 锁死）。
 */
@Data
public class BankReconciliationView {

    private String accountCode;
    private String accountName;
    private String statementNo;
    private String period;
    /** t0：最早一张已确认对账单的期间首日 */
    private LocalDate periodFrom;
    /** t1：选中对账单的期间末日 */
    private LocalDate periodTo;

    /** 银行对账单期末余额 */
    private BigDecimal bankEnd;
    /** 企业账面余额（科目前缀、凭证日期 ≤ t1，全量不截 t0） */
    private BigDecimal bookBalance;
    /** 期初差异 = 企业账在 t0 前一日余额 − 首张对账单期初余额（正数 = 企业账更多） */
    private BigDecimal openingDiff;

    /** 企业已收、银行未收 */
    private BigDecimal bookReceiptNotBank;
    /** 企业已付、银行未付 */
    private BigDecimal bookPaymentNotBank;
    /** 银行已收、企业未收 */
    private BigDecimal bankReceiptNotBook;
    /** 银行已付、企业未付 */
    private BigDecimal bankPaymentNotBook;

    /** 调节后银行余额 = bankEnd + 企业已收银行未收 − 企业已付银行未付 + 银行已付企业未付 − 银行已收企业未收 */
    private BigDecimal adjustedBank;
    /** adjustedBank − bookBalance + openingDiff，期望 0 */
    private BigDecimal diff;
    private Boolean balanced;

    /** 本期初 + 流水合计 ≠ 期末：银行对账单自身不自洽，diff 会带上这块差额（只提示不拦） */
    private Boolean balanceMismatch;

    /** 调节表企业侧未达明细 */
    private List<BankVoucherLineView> bookUnmatched;
    /** 调节表银行侧未达明细 */
    private List<FinBankStatementLine> bankUnmatched;
}
