package com.yichen.sales.support;

import com.yichen.common.spi.ApprovalBizType;
import com.yichen.common.spi.ApprovalCallback;
import com.yichen.sales.service.CreditReleaseService;
import com.yichen.sales.service.SalesDeliveryService;
import com.yichen.sales.service.SalesOrderService;
import com.yichen.sales.service.SalesQuotationService;
import com.yichen.sales.service.SalesReturnService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 销售三张单据的审批落地（M30 / M44）：销售订单 / 销售出库单 / 销售退货单。
 *
 * <p>出库单的落地是「扣库存 + 记账 + 回写已发数量」，退货单的落地是「回库存 + 冲应收 + 记账」，
 * 失败必须让审批整体回滚——这也是 {@link ApprovalCallback} 要求 onApproved 抛异常的原因。</p>
 */
@Component
@RequiredArgsConstructor
public class SalesApprovalCallback implements ApprovalCallback {

    private final SalesOrderService orderService;
    private final SalesQuotationService quotationService;
    private final SalesDeliveryService deliveryService;
    private final SalesReturnService returnService;
    private final CreditReleaseService creditReleaseService;

    @Override
    public String bizType() {
        return ApprovalBizType.SALES_ORDER;
    }

    @Override
    public List<String> bizTypes() {
        return List.of(ApprovalBizType.SALES_QUOTATION, ApprovalBizType.SALES_ORDER,
                ApprovalBizType.SALES_DELIVERY, ApprovalBizType.SALES_RETURN,
                ApprovalBizType.SALES_CREDIT_RELEASE);
    }

    @Override
    public void onApproved(String bizType, Long bizId) {
        switch (bizType) {
            case ApprovalBizType.SALES_QUOTATION -> quotationService.markApproved(bizId);
            case ApprovalBizType.SALES_ORDER -> orderService.markApproved(bizId);
            case ApprovalBizType.SALES_DELIVERY -> deliveryService.markApproved(bizId);
            case ApprovalBizType.SALES_RETURN -> returnService.markApproved(bizId);
            case ApprovalBizType.SALES_CREDIT_RELEASE -> creditReleaseService.markApproved(bizId);
            default -> throw new IllegalStateException("销售模块收到未接入的单据类型：" + bizType);
        }
    }

    @Override
    public void onRejected(String bizType, Long bizId, String comment) {
        switch (bizType) {
            case ApprovalBizType.SALES_QUOTATION -> quotationService.markRejected(bizId, comment);
            case ApprovalBizType.SALES_ORDER -> orderService.markRejected(bizId, comment);
            case ApprovalBizType.SALES_DELIVERY -> deliveryService.markRejected(bizId, comment);
            case ApprovalBizType.SALES_RETURN -> returnService.markRejected(bizId, comment);
            case ApprovalBizType.SALES_CREDIT_RELEASE -> creditReleaseService.markRejected(bizId, comment);
            default -> throw new IllegalStateException("销售模块收到未接入的单据类型：" + bizType);
        }
    }
}
