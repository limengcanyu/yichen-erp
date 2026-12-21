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
import com.yichen.common.spi.StockAdjustVoucherPort;
import com.yichen.inventory.dto.CheckRequest;
import com.yichen.inventory.dto.CheckResponse;
import com.yichen.inventory.entity.InvCheck;
import com.yichen.inventory.entity.InvCheckItem;
import com.yichen.inventory.entity.InvTransaction;
import com.yichen.inventory.mapper.InvCheckItemMapper;
import com.yichen.inventory.mapper.InvCheckMapper;
import com.yichen.workflow.service.ApprovalEngine;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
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
 * 库存盘点单服务：创建时快照账面数量，审核时按差异修正台账（CHECK_IN/CHECK_OUT 流水）
 */
@Service
@RequiredArgsConstructor
public class InvCheckService {

    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final InvCheckMapper checkMapper;
    private final InvCheckItemMapper checkItemMapper;
    private final BaseWarehouseMapper warehouseMapper;
    private final BaseMaterialMapper materialMapper;
    private final InventoryService inventoryService;
    private final ApprovalEngine approvalEngine;
    /** 盘点差异记账（M42）：finance 未装时降级为只改台账，不启动失败 */
    private final ObjectProvider<StockAdjustVoucherPort> adjustVoucherPort;

    private static final String BIZ = ApprovalBizType.INV_CHECK;

    public IPage<InvCheck> page(long pageNum, long pageSize, String keyword, String status) {
        LambdaQueryWrapper<InvCheck> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            wrapper.like(InvCheck::getDocNo, keyword);
        }
        if (StringUtils.hasText(status)) {
            wrapper.eq(InvCheck::getStatus, status);
        }
        wrapper.orderByDesc(InvCheck::getCreatedTime);
        return checkMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
    }

    public CheckResponse detail(Long id) {
        InvCheck check = checkMapper.selectById(id);
        if (check == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "盘点单不存在");
        }
        List<InvCheckItem> items = checkItemMapper.selectList(
                new LambdaQueryWrapper<InvCheckItem>().eq(InvCheckItem::getCheckId, id)
                        .orderByAsc(InvCheckItem::getId));
        return CheckResponse.of(check, items);
    }

    /**
     * 创建盘点单（草稿）：账面数量从台账快照，差异 = 实盘 - 账面
     */
    @Transactional
    public InvCheck create(CheckRequest req) {
        if (req.getWarehouseId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "盘点仓库不能为空");
        }
        BaseWarehouse warehouse = warehouseMapper.selectById(req.getWarehouseId());
        if (warehouse == null || !"ENABLED".equals(warehouse.getStatus())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "仓库不存在或已停用");
        }
        if (req.getItems() == null || req.getItems().isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "盘点明细不能为空");
        }

        InvCheck check = new InvCheck();
        check.setWarehouseId(req.getWarehouseId());
        check.setCheckDate(req.getCheckDate() != null ? req.getCheckDate() : LocalDate.now());
        check.setStatus("DRAFT");
        check.setDocNo(generateDocNo());
        checkMapper.insert(check);

        BigDecimal totalBook = BigDecimal.ZERO;
        BigDecimal totalReal = BigDecimal.ZERO;
        BigDecimal totalDiff = BigDecimal.ZERO;
        Set<String> seen = new HashSet<>();
        for (CheckRequest.Item reqItem : req.getItems()) {
            if (reqItem.getMaterialId() == null || reqItem.getRealQty() == null
                    || reqItem.getRealQty().compareTo(BigDecimal.ZERO) < 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "盘点明细的物料和实盘数量必须有效");
            }
            String batch = org.springframework.util.StringUtils.hasText(reqItem.getBatchNo())
                    ? InventoryService.normalizeBatch(reqItem.getBatchNo()) : InventoryService.BATCH_DEFAULT;
            if (!seen.add(reqItem.getMaterialId() + "#" + batch)) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "盘点明细中物料 + 批次重复");
            }
            BaseMaterial material = materialMapper.selectById(reqItem.getMaterialId());
            if (material == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "物料不存在：id=" + reqItem.getMaterialId());
            }
            // M16-B：账面按批次快照。未指定批次时若该物料仓已有真实批次，必须让人明确盘哪一批，
            // 否则 DEFAULT 桶读成 0，整批货会被算成「盘盈」（比报错更糟）
            var stock = inventoryService.getStock(reqItem.getMaterialId(), req.getWarehouseId(), batch);
            // 判断依据是「有没有真实批次」，不是「DEFAULT 行在不在」——扣空的 DEFAULT 行仍在表里，
            // 按它盘出来账面 0、实盘 N，审核就是把整批货凭空盘盈（真机踩到过）
            if (InventoryService.BATCH_DEFAULT.equals(batch)) {
                long otherBatches = inventoryService.countBatches(reqItem.getMaterialId(), req.getWarehouseId());
                if (otherBatches > 0) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR,
                            material.getName() + " 在该仓已按批次记账（" + otherBatches
                                    + " 个批次），盘点必须指定批次，不能按默认桶盘");
                }
            }
            BigDecimal bookQty = stock == null || stock.getQuantity() == null
                    ? BigDecimal.ZERO : stock.getQuantity();
            BigDecimal price = stock == null || stock.getCostPrice() == null
                    ? BigDecimal.ZERO : stock.getCostPrice();
            BigDecimal diff = reqItem.getRealQty().subtract(bookQty);

            InvCheckItem item = new InvCheckItem();
            item.setCheckId(check.getId());
            item.setMaterialId(reqItem.getMaterialId());
            item.setBatchNo(batch);
            item.setBookQty(bookQty);
            item.setRealQty(reqItem.getRealQty());
            item.setDiffQty(diff);
            item.setPrice(price);
            item.setAmount(diff.multiply(price));
            item.setRemark(reqItem.getRemark());
            item.setRowStatus("NORMAL");
            checkItemMapper.insert(item);

            totalBook = totalBook.add(bookQty);
            totalReal = totalReal.add(reqItem.getRealQty());
            totalDiff = totalDiff.add(diff);
        }
        check.setTotalBookQty(totalBook);
        check.setTotalRealQty(totalReal);
        check.setTotalDiffQty(totalDiff);
        checkMapper.updateById(check);
        return check;
    }

    /**
     * 「审核」按钮：草稿先按规则起流程（命中则挂 SUBMITTED 等审），已提交则完成我这一步。
     * 没配规则时仍是点一次直接调账，既有链路不受影响。
     */
    @Transactional
    public void approve(Long id) {
        InvCheck check = requireCheck(id);
        if ("SUBMITTED".equals(check.getStatus())) {
            approvalEngine.approve(BIZ, id, null);
            return;
        }
        if (!"DRAFT".equals(check.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有草稿状态的盘点单才能审核");
        }
        if (!approvalEngine.start(BIZ, id, check.getDocNo(), diffAmount(id),
                ApprovalBizType.SOURCE_MANUAL)) {
            markApproved(id);
            return;
        }
        check.setStatus("SUBMITTED");
        checkMapper.updateById(check);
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
        InvCheck check = requireCheck(id);
        if (!"SUBMITTED".equals(check.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有待审批的盘点单才能驳回");
        }
        check.setStatus("REJECTED");
        check.setAuditorId(currentUserId());
        check.setAuditTime(LocalDateTime.now());
        checkMapper.updateById(check);
    }

    /**
     * 审核盘点：按差异修正台账（盘盈 CHECK_IN、盘亏 CHECK_OUT）
     */
    @Transactional
    public void markApproved(Long id) {
        InvCheck check = requireCheck(id);
        if (!"DRAFT".equals(check.getStatus()) && !"SUBMITTED".equals(check.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有草稿或待审批状态的盘点单才能审核");
        }
        List<InvCheckItem> items = checkItemMapper.selectList(
                new LambdaQueryWrapper<InvCheckItem>().eq(InvCheckItem::getCheckId, id));
        if (items.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "盘点单没有明细");
        }

        // 单据级净额：同一张盘点单可能既盘盈又盘亏，凭证按净额出一条（设计文档 C2）
        BigDecimal signedAmount = BigDecimal.ZERO;
        for (InvCheckItem item : items) {
            BigDecimal diff = item.getDiffQty() == null ? BigDecimal.ZERO : item.getDiffQty();
            if (diff.compareTo(BigDecimal.ZERO) == 0) {
                continue; // 账实相符，无差异
            }
            // 差异为正盘盈、为负盘亏；adjustQty 直接修正账面（负数时校验不为负库存）
            InvTransaction flow = inventoryService.adjustQtyTx(item.getMaterialId(), check.getWarehouseId(),
                    item.getBatchNo(), diff, item.getPrice(),
                    diff.compareTo(BigDecimal.ZERO) > 0 ? "CHECK_IN" : "CHECK_OUT",
                    "INV_CHECK", check.getId(), check.getDocNo());
            // 净额直接取流水金额：与账页 cost_amount 完全一致，另算一遍早晚对不上
            BigDecimal costAmount = flow == null || flow.getCostAmount() == null
                    ? BigDecimal.ZERO : flow.getCostAmount();
            signedAmount = signedAmount.add(
                    flow != null && flow.getQuantity() != null && flow.getQuantity().signum() < 0
                            ? costAmount.negate() : costAmount);
            // 回写差异修正后金额（按实际入账价）
            item.setAmount(diff.multiply(item.getPrice() == null ? BigDecimal.ZERO : item.getPrice()));
            checkItemMapper.updateById(item);
        }
        // 记账与台账修正同事务：期间已关账会抛 30004，整单回滚（单仍 DRAFT、流水 0 条）
        postCheckVoucher(check, signedAmount);

        check.setStatus("APPROVED");
        check.setAuditorId(currentUserId());
        check.setAuditTime(LocalDateTime.now());
        checkMapper.updateById(check);
    }

    /**
     * 盘点差异记账（盘盈借 1405 / 贷 6602，盘亏反向）。
     *
     * <p>净额为 0（账实相符或同单盈亏相抵）时不生成凭证、也不占幂等键——否则补账永远补不上。
     */
    private void postCheckVoucher(InvCheck check, BigDecimal signedAmount) {
        if (signedAmount == null || signedAmount.signum() == 0) {
            return;
        }
        adjustVoucherPort.ifAvailable(port -> port.postAdjust(new StockAdjustVoucherPort.StockAdjustVoucher(
                "INV_CHECK", check.getId(), check.getDocNo(), LocalDate.now(),
                signedAmount.abs(), signedAmount.signum() > 0,
                signedAmount.signum() > 0 ? "盘盈" : "盘亏")));
    }

    private InvCheck requireCheck(Long id) {
        InvCheck check = checkMapper.selectById(id);
        if (check == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "盘点单不存在");
        }
        return check;
    }

    /** 审批门槛金额：按差异绝对值 × 单价汇总（盘盈盘亏都算影响金额） */
    private BigDecimal diffAmount(Long id) {
        return checkItemMapper.selectList(new LambdaQueryWrapper<InvCheckItem>()
                        .eq(InvCheckItem::getCheckId, id))
                .stream()
                .map(item -> (item.getDiffQty() == null ? BigDecimal.ZERO : item.getDiffQty().abs())
                        .multiply(item.getPrice() == null ? BigDecimal.ZERO : item.getPrice()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    @Transactional
    public void delete(Long id) {
        InvCheck check = checkMapper.selectById(id);
        if (check == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "盘点单不存在");
        }
        if (!"DRAFT".equals(check.getStatus()) && !"REJECTED".equals(check.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有草稿或被驳回的盘点单才能删除");
        }
        checkItemMapper.delete(new LambdaQueryWrapper<InvCheckItem>()
                .eq(InvCheckItem::getCheckId, id));
        checkMapper.deleteById(id);
    }

    /** 盘点单号：CK + yyyyMMdd + 3 位流水 */
    private String generateDocNo() {
        String prefix = "CK" + LocalDate.now().format(DOC_DATE_FMT) + "-";
        InvCheck max = checkMapper.selectOne(new LambdaQueryWrapper<InvCheck>()
                .likeRight(InvCheck::getDocNo, prefix)
                .orderByDesc(InvCheck::getDocNo)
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
