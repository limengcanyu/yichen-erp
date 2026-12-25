package com.yichen.finance.dto;

import com.yichen.finance.entity.FinExpenseClaim;
import com.yichen.finance.entity.FinExpenseClaimItem;
import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/** 报销单详情：单据本体 + 明细 + 合计 */
@Data
public class ExpenseClaimView {
    private FinExpenseClaim claim;
    private List<FinExpenseClaimItem> items;
    /** 待付款金额 = totalAmount（UNPAID 且 APPROVED 时才有意义，前端按状态判断展示） */
    private BigDecimal payableAmount;

    public static ExpenseClaimView of(FinExpenseClaim claim, List<FinExpenseClaimItem> items) {
        ExpenseClaimView view = new ExpenseClaimView();
        view.setClaim(claim);
        view.setItems(items);
        view.setPayableAmount(claim.isAwaitingPayment() ? claim.getTotalAmount() : BigDecimal.ZERO);
        return view;
    }
}
