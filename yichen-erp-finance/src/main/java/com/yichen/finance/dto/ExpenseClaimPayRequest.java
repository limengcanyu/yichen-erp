package com.yichen.finance.dto;

import lombok.Data;

import java.time.LocalDate;

/** 报销单付款（M77 D5）：UNPAID 单在 APPROVED 后付款，记「借 2241 / 贷 1001|1002」 */
@Data
public class ExpenseClaimPayRequest {
    /** 付款日，必须 claim_date <= paidDate <= 今天 */
    private LocalDate paidDate;
    /**
     * 付款科目 1001 / 1002。UNPAID 单在审核时 {@code cashSubjectCode} 为空（钱还没付），
     * 所以付款必须由出纳在这一步指定；为空时默认 1002 银行存款。
     */
    private String cashSubjectCode;
    private String remark;
}
