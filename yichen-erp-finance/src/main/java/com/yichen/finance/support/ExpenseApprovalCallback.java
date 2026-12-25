package com.yichen.finance.support;

import com.yichen.common.spi.ApprovalBizType;
import com.yichen.common.spi.ApprovalCallback;
import com.yichen.finance.service.ExpenseClaimService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 费用报销单的审批落地（M77）：通过时记账并推进状态，驳回时打回 REJECTED。
 *
 * <p>通过路径会在这里生成凭证，所以<b>凭证失败必须让审批整体回滚</b>——例如 {@code claim_date}
 * 所在期间被关账时抛 30004，单据要留在 SUBMITTED 等财务处理，不能出现「流程已结束、账上没凭证」。</p>
 */
@Component
@RequiredArgsConstructor
public class ExpenseApprovalCallback implements ApprovalCallback {

    private final ExpenseClaimService claimService;

    @Override
    public String bizType() {
        return ApprovalBizType.EXPENSE_CLAIM;
    }

    @Override
    public void onApproved(String bizType, Long bizId) {
        claimService.markApproved(bizId);
    }

    @Override
    public void onRejected(String bizType, Long bizId, String comment) {
        claimService.markRejected(bizId, comment);
    }
}
