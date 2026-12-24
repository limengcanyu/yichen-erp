package com.yichen.inventory.support;

import com.yichen.common.spi.ApprovalBizType;
import com.yichen.common.spi.ApprovalCallback;
import com.yichen.inventory.service.InvCheckService;
import com.yichen.inventory.service.InvStatusTransferService;
import com.yichen.inventory.service.SerialDisposalService;
import com.yichen.inventory.service.InvTransferService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 库存四张单据的审批落地（M30 / M70）：盘点 / 调拨 / 库存状态转移 / 序列号处置。
 *
 * <p>这三张单的落地都动库存台账，失败必须让审批整体回滚（库存不足 30001 时任务留在待办），
 * 所以回调里不做任何 try/catch 吞异常。</p>
 */
@Component
@RequiredArgsConstructor
public class InventoryApprovalCallback implements ApprovalCallback {

    private final InvCheckService checkService;
    private final InvTransferService transferService;
    private final InvStatusTransferService statusTransferService;
    private final SerialDisposalService serialDisposalService;

    @Override
    public String bizType() {
        return ApprovalBizType.INV_CHECK;
    }

    @Override
    public List<String> bizTypes() {
        return List.of(ApprovalBizType.INV_CHECK, ApprovalBizType.INV_TRANSFER,
                ApprovalBizType.INV_STATUS_TRANSFER, ApprovalBizType.INV_SERIAL_DISPOSAL);
    }

    @Override
    public void onApproved(String bizType, Long bizId) {
        switch (bizType) {
            case ApprovalBizType.INV_CHECK -> checkService.markApproved(bizId);
            case ApprovalBizType.INV_TRANSFER -> transferService.markApproved(bizId);
            case ApprovalBizType.INV_STATUS_TRANSFER -> statusTransferService.markApproved(bizId);
            case ApprovalBizType.INV_SERIAL_DISPOSAL -> serialDisposalService.markApproved(bizId);
            default -> throw new IllegalStateException("库存模块收到未接入的单据类型：" + bizType);
        }
    }

    @Override
    public void onRejected(String bizType, Long bizId, String comment) {
        switch (bizType) {
            case ApprovalBizType.INV_CHECK -> checkService.markRejected(bizId, comment);
            case ApprovalBizType.INV_TRANSFER -> transferService.markRejected(bizId, comment);
            case ApprovalBizType.INV_STATUS_TRANSFER -> statusTransferService.markRejected(bizId, comment);
            case ApprovalBizType.INV_SERIAL_DISPOSAL -> serialDisposalService.markRejected(bizId, comment);
            default -> throw new IllegalStateException("库存模块收到未接入的单据类型：" + bizType);
        }
    }
}
