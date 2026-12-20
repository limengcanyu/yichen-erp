package com.yichen.inventory.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.ApprovalBizType;
import com.yichen.inventory.dto.TransferRequest;
import com.yichen.inventory.dto.TransferResponse;
import com.yichen.inventory.entity.InvTransfer;
import com.yichen.inventory.entity.InvTransferItem;
import com.yichen.inventory.mapper.InvTransferItemMapper;
import com.yichen.inventory.mapper.InvTransferMapper;
import com.yichen.workflow.service.ApprovalEngine;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 库存调拨单服务：审核时从调出仓扣（TRANSFER_OUT，按源仓成本结转）、调入仓加（TRANSFER_IN）
 */
@Service
@RequiredArgsConstructor
public class InvTransferService {

    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final InvTransferMapper transferMapper;
    private final InvTransferItemMapper transferItemMapper;
    private final BaseWarehouseMapper warehouseMapper;
    private final BaseMaterialMapper materialMapper;
    private final InventoryService inventoryService;
    private final ApprovalEngine approvalEngine;

    private static final String BIZ = ApprovalBizType.INV_TRANSFER;

    public IPage<InvTransfer> page(long pageNum, long pageSize, String keyword, String status) {
        LambdaQueryWrapper<InvTransfer> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            wrapper.like(InvTransfer::getDocNo, keyword);
        }
        if (StringUtils.hasText(status)) {
            wrapper.eq(InvTransfer::getStatus, status);
        }
        wrapper.orderByDesc(InvTransfer::getCreatedTime);
        return transferMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
    }

    public TransferResponse detail(Long id) {
        InvTransfer transfer = transferMapper.selectById(id);
        if (transfer == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "调拨单不存在");
        }
        List<InvTransferItem> items = transferItemMapper.selectList(
                new LambdaQueryWrapper<InvTransferItem>().eq(InvTransferItem::getTransferId, id)
                        .orderByAsc(InvTransferItem::getId));
        return TransferResponse.of(transfer, items);
    }

    /**
     * 创建调拨单（草稿）：调出/调入仓不能相同且必须启用
     */
    @Transactional
    public InvTransfer create(TransferRequest req) {
        if (req.getFromWarehouseId() == null || req.getToWarehouseId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "调出仓和调入仓不能为空");
        }
        if (req.getFromWarehouseId().equals(req.getToWarehouseId())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "调出仓和调入仓不能相同");
        }
        BaseWarehouse from = warehouseMapper.selectById(req.getFromWarehouseId());
        BaseWarehouse to = warehouseMapper.selectById(req.getToWarehouseId());
        if (from == null || !"ENABLED".equals(from.getStatus())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "调出仓不存在或已停用");
        }
        if (to == null || !"ENABLED".equals(to.getStatus())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "调入仓不存在或已停用");
        }
        if (req.getItems() == null || req.getItems().isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "调拨明细不能为空");
        }

        InvTransfer transfer = new InvTransfer();
        transfer.setFromWarehouseId(req.getFromWarehouseId());
        transfer.setToWarehouseId(req.getToWarehouseId());
        transfer.setTransferDate(req.getTransferDate() != null ? req.getTransferDate() : LocalDate.now());
        transfer.setStatus("DRAFT");
        transfer.setDocNo(generateDocNo());
        transferMapper.insert(transfer);

        BigDecimal totalQty = BigDecimal.ZERO;
        Set<String> seen = new HashSet<>();
        for (TransferRequest.Item reqItem : req.getItems()) {
            if (reqItem.getMaterialId() == null || reqItem.getQuantity() == null
                    || reqItem.getQuantity().compareTo(BigDecimal.ZERO) <= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "调拨明细的物料和数量必须有效");
            }
            if (!seen.add(reqItem.getMaterialId() + "#" + (reqItem.getBatchNo() == null ? "" : reqItem.getBatchNo().trim()))) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "调拨明细中物料 + 批次重复");
            }
            BaseMaterial material = materialMapper.selectById(reqItem.getMaterialId());
            if (material == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "物料不存在：id=" + reqItem.getMaterialId());
            }

            InvTransferItem item = new InvTransferItem();
            item.setTransferId(transfer.getId());
            item.setMaterialId(reqItem.getMaterialId());
            // M16-B：空批次存 null（= 审核时源仓 FIFO 分配），不落 DEFAULT，否则就固定只转默认桶
            item.setBatchNo(org.springframework.util.StringUtils.hasText(reqItem.getBatchNo())
                    ? InventoryService.normalizeBatch(reqItem.getBatchNo()) : null);
            item.setQuantity(reqItem.getQuantity());
            item.setRemark(reqItem.getRemark());
            item.setRowStatus("NORMAL");
            transferItemMapper.insert(item);
            totalQty = totalQty.add(item.getQuantity());
        }
        transfer.setTotalQty(totalQty);
        transferMapper.updateById(transfer);
        return transfer;
    }

    /**
     * 「审核」按钮：草稿先按规则起流程（命中则挂 SUBMITTED 等审），已提交则完成我这一步。
     */
    @Transactional
    public void approve(Long id) {
        InvTransfer transfer = requireTransfer(id);
        if ("SUBMITTED".equals(transfer.getStatus())) {
            approvalEngine.approve(BIZ, id, null);
            return;
        }
        if (!"DRAFT".equals(transfer.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有草稿状态的调拨单才能审核");
        }
        if (!approvalEngine.start(BIZ, id, transfer.getDocNo(), qtyAmount(id),
                ApprovalBizType.SOURCE_MANUAL)) {
            markApproved(id);
            return;
        }
        transfer.setStatus("SUBMITTED");
        transferMapper.updateById(transfer);
    }

    /**
     * 驳回：有在途流程就走审批驳回（意见必填、流程终止）；没有流程（该单据未配规则）
     * 则直接打回 REJECTED，与接入审批前一致。
     */
    @Transactional
    public void reject(Long id, String comment) {
        if (approvalEngine.findRunning(BIZ, id) != null) {
            approvalEngine.reject(BIZ, id, comment);
        } else {
            markRejected(id, comment);
        }
    }

    @Transactional
    public void markRejected(Long id, String comment) {
        InvTransfer transfer = requireTransfer(id);
        if (!"SUBMITTED".equals(transfer.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有待审批的调拨单才能驳回");
        }
        transfer.setStatus("REJECTED");
        transfer.setAuditorId(currentUserId());
        transfer.setAuditTime(LocalDateTime.now());
        transferMapper.updateById(transfer);
    }

    /**
     * 审核调拨：先扣调出仓（不足抛 30001 事务回滚），再按源仓成本加到调入仓
     */
    @Transactional
    public void markApproved(Long id) {
        InvTransfer transfer = requireTransfer(id);
        if (!"DRAFT".equals(transfer.getStatus()) && !"SUBMITTED".equals(transfer.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有草稿或待审批状态的调拨单才能审核");
        }
        List<InvTransferItem> items = transferItemMapper.selectList(
                new LambdaQueryWrapper<InvTransferItem>().eq(InvTransferItem::getTransferId, id));
        if (items.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "调拨单没有明细");
        }

        for (InvTransferItem item : items) {
            // 调出仓按批扣减（不足时整个事务回滚，单据保持草稿）：指定批次只扣该批，未指定 FIFO 分配
            com.yichen.inventory.dto.IssueResult issue = inventoryService.issue(item.getMaterialId(),
                    transfer.getFromWarehouseId(), item.getBatchNo(), item.getQuantity(),
                    "TRANSFER_OUT", "INV_TRANSFER", transfer.getId(), transfer.getDocNo());
            // 调入仓按分配结果逐批入账：批次跟着货走，成本按源批成本（跨批转仓会让目标仓出现多批行）
            for (com.yichen.inventory.dto.IssueResult.Allocation allocation : issue.getAllocations()) {
                inventoryService.increase(item.getMaterialId(), transfer.getToWarehouseId(),
                        allocation.getBatchNo(), allocation.getQty(), allocation.getUnitCost(),
                        "TRANSFER_IN", "INV_TRANSFER", transfer.getId(), transfer.getDocNo());
            }
            // 回写结转价（加权平均）与实际批次
            item.setPrice(issue.averageUnitCost());
            item.setBatchNo(issue.batchNos());
            transferItemMapper.updateById(item);
        }

        transfer.setStatus("APPROVED");
        transfer.setAuditorId(currentUserId());
        transfer.setAuditTime(LocalDateTime.now());
        transferMapper.updateById(transfer);
    }

    private InvTransfer requireTransfer(Long id) {
        InvTransfer transfer = transferMapper.selectById(id);
        if (transfer == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "调拨单不存在");
        }
        return transfer;
    }

    /** 审批门槛金额：明细金额缺失时按余量×单价（调拨本身不产生金额，仅用于门槛判定） */
    private BigDecimal qtyAmount(Long id) {
        return transferItemMapper.selectList(new LambdaQueryWrapper<InvTransferItem>()
                        .eq(InvTransferItem::getTransferId, id))
                .stream()
                .map(item -> (item.getQuantity() == null ? BigDecimal.ZERO : item.getQuantity())
                        .multiply(item.getPrice() == null ? BigDecimal.ZERO : item.getPrice()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    @Transactional
    public void delete(Long id) {
        InvTransfer transfer = transferMapper.selectById(id);
        if (transfer == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "调拨单不存在");
        }
        if (!"DRAFT".equals(transfer.getStatus()) && !"REJECTED".equals(transfer.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有草稿或被驳回的调拨单才能删除");
        }
        transferItemMapper.delete(new LambdaQueryWrapper<InvTransferItem>()
                .eq(InvTransferItem::getTransferId, id));
        transferMapper.deleteById(id);
    }

    /** 调拨单号：TF + yyyyMMdd + 3 位流水 */
    private String generateDocNo() {
        String prefix = "TF" + LocalDate.now().format(DOC_DATE_FMT) + "-";
        InvTransfer max = transferMapper.selectOne(new LambdaQueryWrapper<InvTransfer>()
                .likeRight(InvTransfer::getDocNo, prefix)
                .orderByDesc(InvTransfer::getDocNo)
                .last("LIMIT 1"));
        int seq = 1;
        if (max != null && max.getDocNo() != null) {
            try {
                seq = Integer.parseInt(max.getDocNo().substring(prefix.length())) + 1;
            } catch (NumberFormatException ignored) {
            }
        }
        return prefix + String.format("%03d", seq);
    }

    private Long currentUserId() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof Long userId) {
            return userId;
        }
        return null;
    }
}
