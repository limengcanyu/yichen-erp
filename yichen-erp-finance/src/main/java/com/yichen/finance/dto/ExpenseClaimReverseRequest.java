package com.yichen.finance.dto;

import lombok.Data;

/** 报销单红冲请求（M78）：原因必填，谁批准、凭什么 */
@Data
public class ExpenseClaimReverseRequest {
    /** ≤200 字；落 fin_expense_claim.reverse_reason，并写进两张红冲凭证的 remark */
    private String reason;
}
