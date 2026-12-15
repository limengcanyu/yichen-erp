package com.yichen.purchase.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.purchase.dto.PurchaseOrderRequest;
import com.yichen.purchase.dto.PurchaseOrderResponse;
import com.yichen.purchase.entity.PurchaseOrder;
import com.yichen.purchase.entity.PurchaseOrderItem;
import com.yichen.purchase.mapper.PurchaseOrderItemMapper;
import com.yichen.purchase.mapper.PurchaseOrderMapper;
import com.yichen.framework.config.TenantContext;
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
 * 采购订单服务：单据号生成、明细校验、状态机流转
 */
@Service
@RequiredArgsConstructor
public class PurchaseOrderService {

    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final PurchaseOrderMapper orderMapper;
    private final PurchaseOrderItemMapper itemMapper;
    private final BaseMaterialMapper materialMapper;
    private final com.yichen.base.mapper.BaseSupplierMapper supplierMapper;

    public IPage<PurchaseOrder> page(long pageNum, long pageSize, String keyword, String status) {
        LambdaQueryWrapper<PurchaseOrder> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            wrapper.like(PurchaseOrder::getDocNo, keyword);
        }
        if (StringUtils.hasText(status)) {
            wrapper.eq(PurchaseOrder::getStatus, status);
        }
        wrapper.orderByDesc(PurchaseOrder::getCreatedTime);
        return orderMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
    }

    public PurchaseOrderResponse detail(Long id) {
        PurchaseOrder order = requireOrder(id);
        return PurchaseOrderResponse.of(order, listItems(id));
    }

    @Transactional
    public PurchaseOrder create(PurchaseOrderRequest req) {
        validateRequest(req);
        Long tenantId = TenantContext.getTenantId();
        if (tenantId == null) {
            tenantId = 1L;
        }

        PurchaseOrder order = new PurchaseOrder();
        order.setSupplierId(req.getSupplierId());
        order.setOrderDate(req.getOrderDate() != null ? req.getOrderDate() : LocalDate.now());
        order.setRemark(req.getRemark());
        order.setStatus("DRAFT");
        order.setDocNo(generateDocNo(tenantId));
        orderMapper.insert(order);

        BigDecimal total = saveItems(order.getId(), tenantId, req.getItems());
        order.setTotalAmount(total);
        orderMapper.updateById(order);
        return order;
    }

    @Transactional
    public PurchaseOrderResponse update(Long id, PurchaseOrderRequest req) {
        validateRequest(req);
        PurchaseOrder order = requireOrder(id);
        if (!"DRAFT".equals(order.getStatus()) && !"REJECTED".equals(order.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有草稿/被驳回状态的订单才能修改");
        }

        order.setSupplierId(req.getSupplierId());
        order.setOrderDate(req.getOrderDate() != null ? req.getOrderDate() : order.getOrderDate());
        order.setRemark(req.getRemark());
        // 驳回单修改后回到草稿
        if ("REJECTED".equals(order.getStatus())) {
            order.setStatus("DRAFT");
        }
        orderMapper.updateById(order);

        // 明细整体替换：先删旧明细，再插入新明细
        itemMapper.delete(new LambdaQueryWrapper<PurchaseOrderItem>().eq(PurchaseOrderItem::getOrderId, id));
        Long tenantId = order.getTenantId() != null ? order.getTenantId() : 1L;
        BigDecimal total = saveItems(id, tenantId, req.getItems());
        order.setTotalAmount(total);
        orderMapper.updateById(order);
        return detail(id);
    }

    @Transactional
    public void delete(Long id) {
        PurchaseOrder order = requireOrder(id);
        if (!"DRAFT".equals(order.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有草稿状态的订单才能删除");
        }
        itemMapper.delete(new LambdaQueryWrapper<PurchaseOrderItem>().eq(PurchaseOrderItem::getOrderId, id));
        orderMapper.deleteById(id);
    }

    @Transactional
    public void submit(Long id) {
        PurchaseOrder order = requireOrder(id);
        transition(order, "DRAFT", "REJECTED", "SUBMITTED");
    }

    @Transactional
    public void approve(Long id) {
        PurchaseOrder order = requireOrder(id);
        transition(order, "SUBMITTED", "APPROVED");
        order.setAuditorId(currentUserId());
        order.setAuditTime(LocalDateTime.now());
        orderMapper.updateById(order);
    }

    @Transactional
    public void reject(Long id) {
        PurchaseOrder order = requireOrder(id);
        transition(order, "SUBMITTED", "REJECTED");
        order.setAuditorId(currentUserId());
        order.setAuditTime(LocalDateTime.now());
        orderMapper.updateById(order);
    }

    /** 驳回回草稿：仅 REJECTED 可回退，清空审核痕迹，便于重新编辑或删除 */
    @Transactional
    public void reopenToDraft(Long id) {
        PurchaseOrder order = requireOrder(id);
        transition(order, "REJECTED", "DRAFT");
        // updateById 会忽略 null，需用 UpdateWrapper 显式清空审核痕迹
        orderMapper.update(null, new LambdaUpdateWrapper<PurchaseOrder>()
                .eq(PurchaseOrder::getId, id)
                .set(PurchaseOrder::getAuditorId, null)
                .set(PurchaseOrder::getAuditTime, null));
    }

    @Transactional
    public void close(Long id) {
        PurchaseOrder order = requireOrder(id);
        transition(order, "APPROVED", "CLOSED");
    }

    // ---------------- 私有方法 ----------------

    private void transition(PurchaseOrder order, String expected, String target) {
        if (!expected.equals(order.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "单据状态为 " + order.getStatus() + "，不允许流转到 " + target);
        }
        order.setStatus(target);
        orderMapper.updateById(order);
    }

    private void transition(PurchaseOrder order, String expectedA, String expectedB, String target) {
        if (!expectedA.equals(order.getStatus()) && !expectedB.equals(order.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "单据状态为 " + order.getStatus() + "，不允许流转到 " + target);
        }
        order.setStatus(target);
        orderMapper.updateById(order);
    }

    private PurchaseOrder requireOrder(Long id) {
        PurchaseOrder order = orderMapper.selectById(id);
        if (order == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "采购订单不存在");
        }
        return order;
    }

    private List<PurchaseOrderItem> listItems(Long orderId) {
        return itemMapper.selectList(new LambdaQueryWrapper<PurchaseOrderItem>()
                .eq(PurchaseOrderItem::getOrderId, orderId)
                .orderByAsc(PurchaseOrderItem::getId));
    }

    private void validateRequest(PurchaseOrderRequest req) {
        if (req.getSupplierId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "供应商不能为空");
        }
        if (supplierMapper.selectById(req.getSupplierId()) == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "供应商不存在或未启用");
        }
        if (req.getItems() == null || req.getItems().isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "采购明细不能为空");
        }
        Set<Long> seen = new HashSet<>();
        for (PurchaseOrderRequest.Item item : req.getItems()) {
            if (item.getMaterialId() == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "明细物料不能为空");
            }
            BaseMaterial material = materialMapper.selectById(item.getMaterialId());
            if (material == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "物料不存在: " + item.getMaterialId());
            }
            if (item.getQuantity() == null || item.getQuantity().compareTo(BigDecimal.ZERO) <= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "明细数量必须大于 0");
            }
            if (item.getPrice() == null || item.getPrice().compareTo(BigDecimal.ZERO) < 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "明细单价不能为负数");
            }
            if (!seen.add(item.getMaterialId())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "同一物料不能重复出现多条明细");
            }
        }
    }

    /** 保存明细并计算总金额（数量*单价，4 位小数） */
    private BigDecimal saveItems(Long orderId, Long tenantId, List<PurchaseOrderRequest.Item> items) {
        BigDecimal total = BigDecimal.ZERO;
        for (PurchaseOrderRequest.Item req : items) {
            PurchaseOrderItem item = new PurchaseOrderItem();
            item.setOrderId(orderId);
            item.setMaterialId(req.getMaterialId());
            item.setQuantity(req.getQuantity());
            item.setPrice(req.getPrice());
            item.setAmount(req.getQuantity().multiply(req.getPrice()));
            item.setRemark(req.getRemark());
            item.setRowStatus("NORMAL");
            itemMapper.insert(item);
            total = total.add(item.getAmount());
        }
        return total;
    }

    /** 单据号：PO + yyyyMMdd + 3 位流水，按租户隔离取当日最大号 +1 */
    private String generateDocNo(Long tenantId) {
        String datePart = LocalDate.now().format(DOC_DATE_FMT);
        String prefix = "PO" + datePart + "-";
        PurchaseOrder max = orderMapper.selectOne(new LambdaQueryWrapper<PurchaseOrder>()
                .likeRight(PurchaseOrder::getDocNo, prefix)
                .orderByDesc(PurchaseOrder::getDocNo)
                .last("LIMIT 1"));
        int seq = 1;
        if (max != null && max.getDocNo() != null) {
            String seqStr = max.getDocNo().substring(prefix.length());
            try {
                seq = Integer.parseInt(seqStr) + 1;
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
