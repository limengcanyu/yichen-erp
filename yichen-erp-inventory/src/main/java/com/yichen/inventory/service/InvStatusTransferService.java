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
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.dto.StatusTransferRequest;
import com.yichen.inventory.dto.StatusTransferResponse;
import com.yichen.inventory.entity.InvStatusTransfer;
import com.yichen.inventory.entity.InvStatusTransferItem;
import com.yichen.inventory.entity.InvStock;
import com.yichen.inventory.mapper.InvStatusTransferItemMapper;
import com.yichen.inventory.mapper.InvStatusTransferMapper;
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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 库存状态转移单服务（M14）。
 *
 * <p>对标 SAP 移动类型：321 质检→非限制、322 非限制→质检、343 非限制→冻结、344 冻结→非限制；
 * 另外开放「质检→冻结」（不合格隔离）与「冻结→质检」（复检）两个方向。
 * 审核时逐行调 {@link InventoryService#transferStatus}，成本单价不变，只搬数量。
 */
@Service
@RequiredArgsConstructor
public class InvStatusTransferService {

    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final String U = InventoryService.STATUS_UNRESTRICTED;
    private static final String Q = InventoryService.STATUS_QC;
    private static final String B = InventoryService.STATUS_BLOCKED;

    /** 允许的方向：from→to → 移动类型编码（写进库存流水 transType，便于按方向报表） */
    private static final Map<String, String> DIRECTIONS = Map.of(
            U + ">" + Q, "UN_TO_QC",
            U + ">" + B, "UN_TO_BLOCK",
            Q + ">" + U, "QC_TO_UN",
            Q + ">" + B, "QC_TO_BLOCK",
            B + ">" + U, "BLOCK_TO_UN",
            B + ">" + Q, "BLOCK_TO_QC"
    );

    private final InvStatusTransferMapper transferMapper;
    private final InvStatusTransferItemMapper itemMapper;
    private final BaseMaterialMapper materialMapper;
    private final BaseWarehouseMapper warehouseMapper;
    private final InventoryService inventoryService;
    private final ApprovalEngine approvalEngine;

    private static final String BIZ = ApprovalBizType.INV_STATUS_TRANSFER;

    public IPage<InvStatusTransfer> page(long pageNum, long pageSize, String keyword, String status,
                                        String fromStatus, String toStatus) {
        LambdaQueryWrapper<InvStatusTransfer> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            wrapper.like(InvStatusTransfer::getDocNo, keyword);
        }
        if (StringUtils.hasText(status)) {
            wrapper.eq(InvStatusTransfer::getStatus, status);
        }
        if (StringUtils.hasText(fromStatus)) {
            wrapper.eq(InvStatusTransfer::getFromStatus, fromStatus);
        }
        if (StringUtils.hasText(toStatus)) {
            wrapper.eq(InvStatusTransfer::getToStatus, toStatus);
        }
        wrapper.orderByDesc(InvStatusTransfer::getCreatedTime);
        return transferMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
    }

    public StatusTransferResponse detail(Long id) {
        InvStatusTransfer transfer = transferMapper.selectById(id);
        if (transfer == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "状态转移单不存在");
        }
        List<InvStatusTransferItem> items = itemMapper.selectList(
                new LambdaQueryWrapper<InvStatusTransferItem>()
                        .eq(InvStatusTransferItem::getTransferId, id)
                        .orderByAsc(InvStatusTransferItem::getLineNo));
        fillNames(items, transfer.getFromStatus());
        return StatusTransferResponse.of(transfer, items);
    }

    /**
     * 创建草稿：校验方向白名单 + 明细数量不超过源状态现有库存（创建时软校验，审核时再硬校验一次）
     */
    @Transactional
    public InvStatusTransfer create(StatusTransferRequest req) {
        String from = InventoryService.normalizeStatus(req.getFromStatus());
        String to = InventoryService.normalizeStatus(req.getToStatus());
        String transType = DIRECTIONS.get(from + ">" + to);
        if (transType == null) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "不支持的状态方向：" + InventoryService.statusLabel(from) + " → " + InventoryService.statusLabel(to));
        }
        if (req.getItems() == null || req.getItems().isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "转移明细不能为空");
        }

        InvStatusTransfer transfer = new InvStatusTransfer();
        transfer.setFromStatus(from);
        transfer.setToStatus(to);
        transfer.setStatus("DRAFT");
        transfer.setDocNo(generateDocNo());
        transfer.setRemark(req.getRemark());
        transferMapper.insert(transfer);

        Set<String> seen = new HashSet<>();
        int lineNo = 1;
        for (StatusTransferRequest.Item reqItem : req.getItems()) {
            if (reqItem.getMaterialId() == null || reqItem.getWarehouseId() == null || reqItem.getQuantity() == null
                    || reqItem.getQuantity().compareTo(BigDecimal.ZERO) <= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "明细的物料、仓库、数量（>0）不能为空");
            }
            if (!seen.add(reqItem.getMaterialId() + "#" + reqItem.getWarehouseId() + "#"
                    + InventoryService.normalizeBatch(reqItem.getBatchNo()))) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "同一物料同一仓库同一批次在明细中重复");
            }
            BaseMaterial material = materialMapper.selectById(reqItem.getMaterialId());
            if (material == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "物料不存在：id=" + reqItem.getMaterialId());
            }
            BaseWarehouse warehouse = warehouseMapper.selectById(reqItem.getWarehouseId());
            if (warehouse == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "仓库不存在：id=" + reqItem.getWarehouseId());
            }
            String batch = InventoryService.normalizeBatch(reqItem.getBatchNo());
            InvStock stock = inventoryService.getStock(reqItem.getMaterialId(), reqItem.getWarehouseId(), batch);
            BigDecimal sourceQty = stock == null ? BigDecimal.ZERO
                    : InventoryService.statusQty(stock, from);
            if (reqItem.getQuantity().compareTo(sourceQty) > 0) {
                throw new BusinessException(ErrorCode.STOCK_NOT_ENOUGH,
                        material.getName() + "（批次 " + batch + "）的" + InventoryService.statusLabel(from) + "只有 "
                                + sourceQty.stripTrailingZeros().toPlainString() + "，不够转移 "
                                + reqItem.getQuantity().stripTrailingZeros().toPlainString());
            }

            InvStatusTransferItem item = new InvStatusTransferItem();
            item.setTransferId(transfer.getId());
            item.setLineNo(lineNo++);
            item.setMaterialId(reqItem.getMaterialId());
            item.setWarehouseId(reqItem.getWarehouseId());
            item.setBatchNo(batch);
            item.setQuantity(reqItem.getQuantity());
            item.setRowStatus("NORMAL");
            item.setRemark(reqItem.getRemark());
            itemMapper.insert(item);
        }
        return transfer;
    }

    /**
     * 「审核」按钮：草稿先按规则起流程（命中则挂 SUBMITTED 等审），已提交则完成我这一步。
     *
     * <p>MES 质量判定的自动放行**不走这里**，它直接调 {@link #markApproved(Long)}——系统代审不该排队等人工。</p>
     */
    @Transactional
    public void approve(Long id) {
        InvStatusTransfer transfer = requireTransfer(id);
        if ("SUBMITTED".equals(transfer.getStatus())) {
            approvalEngine.approve(BIZ, id, null);
            return;
        }
        if (!"DRAFT".equals(transfer.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有草稿状态的转移单才能审核");
        }
        if (!approvalEngine.start(BIZ, id, transfer.getDocNo(), BigDecimal.ZERO,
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
        InvStatusTransfer transfer = requireTransfer(id);
        if (!"SUBMITTED".equals(transfer.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有待审批的转移单才能驳回");
        }
        transfer.setStatus("REJECTED");
        transfer.setAuditorId(currentUserId());
        transfer.setAuditTime(LocalDateTime.now());
        transferMapper.updateById(transfer);
    }

    /**
     * 审核：逐行搬数量。源状态不足时 transferStatus 的条件更新会失败并整单回滚，
     * 避免两张草稿排队时都以为库存够用。
     *
     * <p>金额传 0 的后果：只能命中「无金额门槛」的规则（C17），质量放行这类自动单本来也不该配金额门槛。</p>
     */
    @Transactional
    public void markApproved(Long id) {
        InvStatusTransfer transfer = requireTransfer(id);
        if (!"DRAFT".equals(transfer.getStatus()) && !"SUBMITTED".equals(transfer.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有草稿或待审批状态的转移单才能审核");
        }
        List<InvStatusTransferItem> items = itemMapper.selectList(
                new LambdaQueryWrapper<InvStatusTransferItem>()
                        .eq(InvStatusTransferItem::getTransferId, id)
                        .orderByAsc(InvStatusTransferItem::getLineNo));
        if (items.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "转移单没有明细");
        }
        String transType = DIRECTIONS.get(transfer.getFromStatus() + ">" + transfer.getToStatus());
        if (transType == null) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "转移单的方向不在允许范围内");
        }
        for (InvStatusTransferItem item : items) {
            inventoryService.transferStatus(item.getMaterialId(), item.getWarehouseId(),
                    InventoryService.normalizeBatch(item.getBatchNo()), item.getQuantity(),
                    transfer.getFromStatus(), transfer.getToStatus(), transType,
                    "STATUS_TRANSFER", transfer.getId(), transfer.getDocNo());
        }
        transfer.setStatus("APPROVED");
        transfer.setAuditorId(currentUserId());
        transfer.setAuditTime(LocalDateTime.now());
        transferMapper.updateById(transfer);
    }

    private InvStatusTransfer requireTransfer(Long id) {
        InvStatusTransfer transfer = transferMapper.selectById(id);
        if (transfer == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "状态转移单不存在");
        }
        return transfer;
    }

    @Transactional
    public void delete(Long id) {
        InvStatusTransfer transfer = transferMapper.selectById(id);
        if (transfer == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "状态转移单不存在");
        }
        if (!"DRAFT".equals(transfer.getStatus()) && !"REJECTED".equals(transfer.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有草稿或被驳回的转移单才能删除");
        }
        itemMapper.delete(new LambdaQueryWrapper<InvStatusTransferItem>()
                .eq(InvStatusTransferItem::getTransferId, id));
        transferMapper.deleteById(id);
    }

    /**
     * 明细回填名称与源状态现有数量（详情展示用，一次批量查询，不做 N+1）
     */
    private void fillNames(List<InvStatusTransferItem> items, String fromStatus) {
        if (items.isEmpty()) {
            return;
        }
        Set<Long> materialIds = new HashSet<>();
        Set<Long> warehouseIds = new HashSet<>();
        for (InvStatusTransferItem item : items) {
            materialIds.add(item.getMaterialId());
            warehouseIds.add(item.getWarehouseId());
        }
        Map<Long, BaseMaterial> materials = new HashMap<>();
        for (BaseMaterial m : materialMapper.selectBatchIds(materialIds)) {
            materials.put(m.getId(), m);
        }
        Map<Long, BaseWarehouse> warehouses = new HashMap<>();
        for (BaseWarehouse w : warehouseMapper.selectBatchIds(warehouseIds)) {
            warehouses.put(w.getId(), w);
        }
        for (InvStatusTransferItem item : items) {
            BaseMaterial m = materials.get(item.getMaterialId());
            if (m != null) {
                item.setMaterialCode(m.getCode());
                item.setMaterialName(m.getName());
            }
            BaseWarehouse w = warehouses.get(item.getWarehouseId());
            if (w != null) {
                item.setWarehouseName(w.getName());
            }
            InvStock stock = inventoryService.getStock(item.getMaterialId(), item.getWarehouseId(),
                    InventoryService.normalizeBatch(item.getBatchNo()));
            item.setSourceQty(stock == null ? BigDecimal.ZERO : InventoryService.statusQty(stock, fromStatus));
        }
    }

    /** 转移单号：ST + yyyyMMdd + '-' + 3 位流水（含已删行取号，避免删单后回退撞唯一索引） */
    private String generateDocNo() {
        String prefix = "ST" + LocalDate.now().format(DOC_DATE_FMT) + "-";
        Long tenantId = TenantContext.getTenantId() == null ? 1L : TenantContext.getTenantId();
        String max = transferMapper.selectMaxDocNoIncludeDeleted(tenantId, prefix + "%");
        int seq = 1;
        if (max != null && max.length() > prefix.length()) {
            try {
                seq = Integer.parseInt(max.substring(prefix.length())) + 1;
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
