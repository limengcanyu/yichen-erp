package com.yichen.purchase.support;

import com.yichen.common.spi.ApprovalBizType;
import com.yichen.common.spi.ApprovalCallback;
import com.yichen.purchase.service.PurchaseOrderService;
import com.yichen.purchase.service.PurchaseQuotationService;
import com.yichen.purchase.service.PurchaseReceiveService;
import com.yichen.purchase.service.PurchaseRequisitionService;
import com.yichen.purchase.service.PurchaseReturnService;
import com.yichen.purchase.service.SubcontractService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 采购五张单据的审批落地（M30 / M43 / M49）：请购单 / 报价单 / 采购订单 / 入库单 / 退货单。
 *
 * <p>几类单据共享一套「状态 + 审核人」落地逻辑，所以一个回调类覆盖多种 bizType，
 * 而不是拆成几个几乎一样的类。{@code bizType} 用来区分落到哪个 service。</p>
 */
@Component
@RequiredArgsConstructor
public class PurchaseApprovalCallback implements ApprovalCallback {

    private final PurchaseRequisitionService requisitionService;
    private final PurchaseQuotationService quotationService;
    private final PurchaseOrderService orderService;
    private final PurchaseReceiveService receiveService;
    private final PurchaseReturnService returnService;
    private final SubcontractService subcontractService;

    @Override
    public String bizType() {
        return ApprovalBizType.PURCHASE_ORDER;
    }

    @Override
    public List<String> bizTypes() {
        return List.of(ApprovalBizType.PURCHASE_REQUISITION, ApprovalBizType.PURCHASE_QUOTATION,
                ApprovalBizType.PURCHASE_ORDER, ApprovalBizType.PURCHASE_RECEIVE, ApprovalBizType.PURCHASE_RETURN,
                ApprovalBizType.SUBCONTRACT);
    }

    @Override
    public void onApproved(String bizType, Long bizId) {
        switch (bizType) {
            case ApprovalBizType.PURCHASE_REQUISITION -> requisitionService.markApproved(bizId);
            case ApprovalBizType.PURCHASE_QUOTATION -> quotationService.markApproved(bizId);
            case ApprovalBizType.PURCHASE_ORDER -> orderService.markApproved(bizId);
            case ApprovalBizType.PURCHASE_RECEIVE -> receiveService.markApproved(bizId);
            case ApprovalBizType.PURCHASE_RETURN -> returnService.markApproved(bizId);
            case ApprovalBizType.SUBCONTRACT -> subcontractService.markApproved(bizId);
            default -> throw new IllegalStateException("采购模块收到未接入的单据类型：" + bizType);
        }
    }

    @Override
    public void onRejected(String bizType, Long bizId, String comment) {
        switch (bizType) {
            case ApprovalBizType.PURCHASE_REQUISITION -> requisitionService.markRejected(bizId, comment);
            case ApprovalBizType.PURCHASE_QUOTATION -> quotationService.markRejected(bizId, comment);
            case ApprovalBizType.PURCHASE_ORDER -> orderService.markRejected(bizId, comment);
            case ApprovalBizType.PURCHASE_RECEIVE -> receiveService.markRejected(bizId, comment);
            case ApprovalBizType.PURCHASE_RETURN -> returnService.markRejected(bizId, comment);
            case ApprovalBizType.SUBCONTRACT -> subcontractService.markRejected(bizId, comment);
            default -> throw new IllegalStateException("采购模块收到未接入的单据类型：" + bizType);
        }
    }
}
