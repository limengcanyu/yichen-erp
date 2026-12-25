package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 科目明细账的一行 = 一条凭证分录（M74）。
 *
 * <p>{@link #docNo} / {@link #bizType} / {@link #bizNo} <b>全部来自凭证头</b>：
 * {@code fin_voucher_line.doc_no} 从来没被写过（真机 655 条全 NULL），
 * 取行表的这一列一定拿不到凭证号（{@code docs/general-ledger-design.md} D2）。</p>
 */
@Data
public class LedgerRowView {
    private LocalDate voucherDate;
    private String docNo;
    private String bizType;
    /** {@link com.yichen.finance.constant.VoucherBizType} 的中文名 */
    private String bizTypeName;
    private String bizNo;
    private String summary;
    private String subjectCode;
    private String subjectName;
    private BigDecimal debitAmount;
    private BigDecimal creditAmount;
    /** 借 / 贷 / 平 —— 按科目方向口径判定 */
    private String direction;
    /** 带符号余额（口径与 {@code SubjectBalanceRow.balance} 一致，前端显示 abs + direction） */
    private BigDecimal balance;
}
