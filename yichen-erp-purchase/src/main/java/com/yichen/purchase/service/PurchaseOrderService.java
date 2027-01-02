package com.yichen.purchase.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.base.service.SupplierService;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.ApprovalBizType;
import com.yichen.workflow.service.ApprovalEngine;
import com.yichen.finance.service.InvoiceQueryService;
import com.yichen.purchase.dto.DeliveryAlertView;
import com.yichen.purchase.dto.PurchaseOrderRequest;
import com.yichen.purchase.dto.PurchaseOrderResponse;
import com.yichen.purchase.dto.PurchasePriceQuoteView;
import com.yichen.purchase.entity.PurchaseOrder;
import com.yichen.purchase.entity.PurchaseOrderItem;
import com.yichen.purchase.entity.PurchaseReceiveItem;
import com.yichen.purchase.entity.PurchaseReceive;
import com.yichen.purchase.mapper.PurchaseOrderItemMapper;
import com.yichen.purchase.mapper.PurchaseOrderMapper;
import com.yichen.purchase.mapper.PurchaseReceiveMapper;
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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 采购订单服务：单据号生成、明细校验、状态机流转
 */
@Service
@RequiredArgsConstructor
public class PurchaseOrderService {

    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    /** 到货状态：逾期未到 */
    public static final String DELIVERY_OVERDUE = "OVERDUE";
    /** 到货状态：N 日内到期 */
    public static final String DELIVERY_DUE_SOON = "DUE_SOON";

    /** 开票状态：未开票 / 部分开票 / 已开票（分母是已入库金额） */
    public static final String INVOICE_NOT = "NOT_INVOICED";
    public static final String INVOICE_PARTIAL = "PARTIAL";
    public static final String INVOICE_DONE = "INVOICED";

    private final PurchaseOrderMapper orderMapper;
    private final PurchaseOrderItemMapper itemMapper;
    private final BaseMaterialMapper materialMapper;
    private final com.yichen.base.mapper.BaseSupplierMapper supplierMapper;
    /** 供应商准入（M138）：停用/暂停采购校验 */
    private final SupplierService supplierService;
    /** 采购取价（M136）：协议 > 物料参考进价 > 无 */
    private final PurchasePriceResolver priceResolver;
    private final PurchaseReceiveMapper receiveMapper;
    private final com.yichen.purchase.mapper.PurchaseReceiveItemMapper receiveItemMapper;
    private final InvoiceQueryService invoiceQueryService;
    private final ApprovalEngine approvalEngine;

    private static final String BIZ = ApprovalBizType.PURCHASE_ORDER;

    /**
     * 列表：可按到货状态筛「逾期未到 / N 日内到期」。
     * 逾期只算已审批且还有未收数量的单——草稿还没形成采购承诺，收完的也不再是问题。
     */
    public IPage<PurchaseOrder> page(long pageNum, long pageSize, String keyword, String status,
                                     String deliveryStatus, int dueSoonDays, String sourcePrNo) {
        return page(pageNum, pageSize, keyword, status, deliveryStatus, dueSoonDays, sourcePrNo, null);
    }

    /**
     * 列表（M12-K-A 加「开票状态」筛选）。
     * 开票状态的分母是已入库金额（应付），不是订单总额——没收的货本来就不该开票。
     */
    public IPage<PurchaseOrder> page(long pageNum, long pageSize, String keyword, String status,
                                     String deliveryStatus, int dueSoonDays, String sourcePrNo,
                                     String invoiceStatus) {
        Set<Long> invoiceMatched = null;
        if (StringUtils.hasText(invoiceStatus)) {
            List<PurchaseOrder> candidates = orderMapper.selectList(buildBaseWrapper(keyword, status, sourcePrNo));
            if (candidates.isEmpty()) {
                return new Page<>(pageNum, pageSize);
            }
            fillInvoiceFields(candidates);
            invoiceMatched = candidates.stream()
                    .filter(o -> invoiceStatus.equalsIgnoreCase(o.getInvoiceStatus()))
                    .map(PurchaseOrder::getId).collect(Collectors.toSet());
            if (invoiceMatched.isEmpty()) {
                return new Page<>(pageNum, pageSize);
            }
        }
        LambdaQueryWrapper<PurchaseOrder> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            wrapper.like(PurchaseOrder::getDocNo, keyword);
        }
        if (StringUtils.hasText(status)) {
            wrapper.eq(PurchaseOrder::getStatus, status);
        }
        if (StringUtils.hasText(sourcePrNo)) {
            wrapper.like(PurchaseOrder::getSourcePrNo, sourcePrNo);
        }
        LocalDate today = LocalDate.now();
        if (DELIVERY_OVERDUE.equals(deliveryStatus)) {
            wrapper.eq(PurchaseOrder::getStatus, "APPROVED").lt(PurchaseOrder::getDeliveryDate, today);
        } else if (DELIVERY_DUE_SOON.equals(deliveryStatus)) {
            wrapper.eq(PurchaseOrder::getStatus, "APPROVED")
                    .ge(PurchaseOrder::getDeliveryDate, today)
                    .le(PurchaseOrder::getDeliveryDate, today.plusDays(Math.max(dueSoonDays, 0)));
        }
        if (DELIVERY_OVERDUE.equals(deliveryStatus) || DELIVERY_DUE_SOON.equals(deliveryStatus)) {
            Set<Long> openOrderIds = openOrderIds(wrapper);
            if (openOrderIds.isEmpty()) {
                return new Page<>(pageNum, pageSize);
            }
            wrapper.in(PurchaseOrder::getId, openOrderIds);
        }
        if (invoiceMatched != null) {
            wrapper.in(PurchaseOrder::getId, invoiceMatched);
        }
        wrapper.orderByDesc(PurchaseOrder::getCreatedTime);
        IPage<PurchaseOrder> page = orderMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
        fillDeliveryFields(page.getRecords(), today);
        fillInvoiceFields(page.getRecords());
        return page;
    }

    /** 基础筛选（关键词/状态/来源请购单），开票状态两跳复用 */
    private LambdaQueryWrapper<PurchaseOrder> buildBaseWrapper(String keyword, String status, String sourcePrNo) {
        LambdaQueryWrapper<PurchaseOrder> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            wrapper.like(PurchaseOrder::getDocNo, keyword);
        }
        if (StringUtils.hasText(status)) {
            wrapper.eq(PurchaseOrder::getStatus, status);
        }
        if (StringUtils.hasText(sourcePrNo)) {
            wrapper.like(PurchaseOrder::getSourcePrNo, sourcePrNo);
        }
        return wrapper;
    }

    /**
     * 列表展示字段：已入库金额、已开票金额、开票状态。
     * 一次查本页订单的入库单，再一次查应付金额汇总，无 N+1。
     */
    private void fillInvoiceFields(List<PurchaseOrder> orders) {
        if (orders == null || orders.isEmpty()) {
            return;
        }
        List<Long> orderIds = orders.stream().map(PurchaseOrder::getId).toList();
        List<PurchaseReceive> receives = receiveMapper.selectList(new LambdaQueryWrapper<PurchaseReceive>()
                .in(PurchaseReceive::getOrderId, orderIds));
        if (receives.isEmpty()) {
            orders.forEach(o -> {
                o.setReceivedAmount(BigDecimal.ZERO);
                o.setInvoicedAmount(BigDecimal.ZERO);
                o.setInvoiceStatus(INVOICE_NOT);
            });
            return;
        }
        Map<Long, List<Long>> receiveIdsByOrder = new HashMap<>();
        for (PurchaseReceive receive : receives) {
            receiveIdsByOrder.computeIfAbsent(receive.getOrderId(), k -> new ArrayList<>()).add(receive.getId());
        }
        Set<Long> receiveIds = receives.stream().map(PurchaseReceive::getId).collect(Collectors.toSet());
        Map<Long, BigDecimal> receivedByReceive = invoiceQueryService.payableAmountByReceiveIds(receiveIds);
        Map<Long, BigDecimal> invoicedByReceive = invoiceQueryService.invoicedAmountByReceiveIds(receiveIds);
        for (PurchaseOrder order : orders) {
            BigDecimal received = BigDecimal.ZERO;
            BigDecimal invoiced = BigDecimal.ZERO;
            for (Long receiveId : receiveIdsByOrder.getOrDefault(order.getId(), List.of())) {
                received = received.add(receivedByReceive.getOrDefault(receiveId, BigDecimal.ZERO));
                invoiced = invoiced.add(invoicedByReceive.getOrDefault(receiveId, BigDecimal.ZERO));
            }
            order.setReceivedAmount(received);
            order.setInvoicedAmount(invoiced);
            if (received.signum() <= 0 || invoiced.signum() <= 0) {
                order.setInvoiceStatus(INVOICE_NOT);
            } else if (invoiced.compareTo(received) < 0) {
                order.setInvoiceStatus(INVOICE_PARTIAL);
            } else {
                order.setInvoiceStatus(INVOICE_DONE);
            }
        }
    }

    /** 候选单里还有未收完行的订单 id（交期筛选的第二跳，避免手写 join） */
    private Set<Long> openOrderIds(LambdaQueryWrapper<PurchaseOrder> wrapper) {
        List<PurchaseOrder> candidates = orderMapper.selectList(wrapper);
        if (candidates.isEmpty()) {
            return Set.of();
        }
        List<Long> ids = candidates.stream().map(PurchaseOrder::getId).toList();
        return itemMapper.selectList(new LambdaQueryWrapper<PurchaseOrderItem>()
                        .in(PurchaseOrderItem::getOrderId, ids)
                        .apply("quantity > COALESCE(received_qty, 0)"))
                .stream().map(PurchaseOrderItem::getOrderId).collect(Collectors.toSet());
    }

    /** 列表展示字段：逾期天数与未收数量 */
    private void fillDeliveryFields(List<PurchaseOrder> orders, LocalDate today) {
        if (orders.isEmpty()) {
            return;
        }
        List<Long> ids = orders.stream().map(PurchaseOrder::getId).toList();
        Map<Long, BigDecimal> openByOrder = new HashMap<>();
        for (PurchaseOrderItem item : itemMapper.selectList(new LambdaQueryWrapper<PurchaseOrderItem>()
                .in(PurchaseOrderItem::getOrderId, ids))) {
            BigDecimal open = nvl(item.getQuantity()).subtract(nvl(item.getReceivedQty()));
            if (open.signum() > 0) {
                openByOrder.merge(item.getOrderId(), open, BigDecimal::add);
            }
        }
        for (PurchaseOrder order : orders) {
            BigDecimal openQty = openByOrder.getOrDefault(order.getId(), BigDecimal.ZERO);
            order.setOpenQty(openQty);
            if (order.getDeliveryDate() != null && openQty.signum() > 0
                    && "APPROVED".equals(order.getStatus()) && order.getDeliveryDate().isBefore(today)) {
                order.setOverdueDays((int) java.time.temporal.ChronoUnit.DAYS.between(order.getDeliveryDate(), today));
            }
        }
    }

    /** 到货提醒（工作台/催货清单）：逾期 + N 日内到期，按交期升序，行级返回 */
    public List<DeliveryAlertView> deliveryAlerts(int days) {
        LocalDate today = LocalDate.now();
        LocalDate horizon = today.plusDays(Math.max(days, 0));
        List<PurchaseOrder> orders = orderMapper.selectList(new LambdaQueryWrapper<PurchaseOrder>()
                .eq(PurchaseOrder::getStatus, "APPROVED")
                .le(PurchaseOrder::getDeliveryDate, horizon));
        if (orders.isEmpty()) {
            return List.of();
        }
        Map<Long, PurchaseOrder> byId = new HashMap<>();
        orders.forEach(o -> byId.put(o.getId(), o));
        Map<Long, String> supplierNames = new HashMap<>();
        List<PurchaseOrderItem> items = itemMapper.selectList(new LambdaQueryWrapper<PurchaseOrderItem>()
                .in(PurchaseOrderItem::getOrderId, byId.keySet())
                .apply("quantity > COALESCE(received_qty, 0)"));
        Map<Long, BaseMaterial> materials = materialMapper.selectBatchIds(
                        items.stream().map(PurchaseOrderItem::getMaterialId).distinct().toList())
                .stream().collect(Collectors.toMap(BaseMaterial::getId, m -> m));

        List<DeliveryAlertView> views = new ArrayList<>();
        for (PurchaseOrderItem item : items) {
            PurchaseOrder order = byId.get(item.getOrderId());
            if (order == null || order.getDeliveryDate() == null) {
                continue;
            }
            DeliveryAlertView view = new DeliveryAlertView();
            view.setOrderId(order.getId());
            view.setOrderNo(order.getDocNo());
            view.setSupplierId(order.getSupplierId());
            view.setSupplierName(supplierNames.computeIfAbsent(order.getSupplierId(), sid -> {
                var supplier = supplierMapper.selectById(sid);
                return supplier == null ? null : supplier.getName();
            }));
            view.setDeliveryDate(order.getDeliveryDate());
            view.setAlertStatus(order.getDeliveryDate().isBefore(today) ? DELIVERY_OVERDUE : DELIVERY_DUE_SOON);
            view.setDaysDiff((int) java.time.temporal.ChronoUnit.DAYS.between(order.getDeliveryDate(), today));
            view.setMaterialId(item.getMaterialId());
            BaseMaterial material = materials.get(item.getMaterialId());
            view.setMaterialCode(material == null ? null : material.getCode());
            view.setMaterialName(material == null ? null : material.getName());
            view.setQuantity(nvl(item.getQuantity()));
            view.setReceivedQty(nvl(item.getReceivedQty()));
            view.setOpenQty(nvl(item.getQuantity()).subtract(nvl(item.getReceivedQty())));
            views.add(view);
        }
        views.sort(java.util.Comparator.comparing(DeliveryAlertView::getDeliveryDate));
        return views;
    }

    private BigDecimal nvl(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    public PurchaseOrderResponse detail(Long id) {
        PurchaseOrder order = requireOrder(id);
        fillInvoiceFields(List.of(order));
        List<PurchaseOrderItem> items = listItems(id);
        fillInvoicedQty(items);
        return PurchaseOrderResponse.of(order, items);
    }

    /** 行级已开票数量（M12-K-B）：订单行 → 入库行 invoiced_qty 汇总，一次 in 查询 */
    private void fillInvoicedQty(List<PurchaseOrderItem> items) {
        if (items == null || items.isEmpty()) {
            return;
        }
        java.util.List<Long> ids = items.stream().map(PurchaseOrderItem::getId)
                .filter(java.util.Objects::nonNull).toList();
        if (ids.isEmpty()) {
            return;
        }
        java.util.Map<Long, java.math.BigDecimal> qtyByItem = receiveItemMapper
                .sumInvoicedQtyByOrderItem(ids).stream()
                .filter(row -> row.getOrderItemId() != null && row.getInvoicedQty() != null)
                .collect(java.util.stream.Collectors.toMap(
                        PurchaseReceiveItem::getOrderItemId, PurchaseReceiveItem::getInvoicedQty, (a, b) -> a));
        for (PurchaseOrderItem item : items) {
            item.setInvoicedQty(qtyByItem.getOrDefault(item.getId(), java.math.BigDecimal.ZERO));
        }
    }

    @Transactional
    public PurchaseOrder create(PurchaseOrderRequest req) {
        return create(req, null, null);
    }

    /**
     * 带来源的创建：请购单转单时由服务内部调用，来源不放在请求 DTO 里以免调用方伪造。
     */
    @Transactional
    public PurchaseOrder create(PurchaseOrderRequest req, Long sourcePrId, String sourcePrNo) {
        validateRequest(req);
        Long tenantId = TenantContext.getTenantId();
        if (tenantId == null) {
            tenantId = 1L;
        }

        PurchaseOrder order = new PurchaseOrder();
        order.setSupplierId(req.getSupplierId());
        order.setOrderDate(req.getOrderDate() != null ? req.getOrderDate() : LocalDate.now());
        order.setPaymentDays(req.getPaymentDays());
        order.setRemark(req.getRemark());
        order.setSourcePrId(sourcePrId);
        order.setSourcePrNo(sourcePrNo);
        order.setStatus("DRAFT");
        // 价税模式（M146）：留空 = 含税，与全部历史单据一致
        order.setTaxMode(com.yichen.common.util.TaxMode.normalize(req.getTaxMode()));
        order.setDocNo(generateDocNo(tenantId));
        orderMapper.insert(order);

        BigDecimal total = saveItems(order.getId(), tenantId, req.getItems(), order.getTaxMode());
        order.setTotalAmount(total);
        order.setDeliveryDate(earliestDelivery(order.getId()));
        orderMapper.updateById(order);
        return order;
    }

    /**
     * 回填来源采购报价单（M49）：由 {@code PurchaseQuotationService.convert} 在订单建好后调用。
     *
     * <p>刻意不塞进 {@code create}：{@code create(req, Long, String)} 这个签名已被「请购转单」
     * 占用（sourcePrId/sourcePrNo），Java 无法用同签名区分两种来源，只能事后回填。</p>
     */
    @Transactional
    public void assignSourceQuotation(Long orderId, Long quotationId, String quotationNo) {
        orderMapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<PurchaseOrder>()
                .eq(PurchaseOrder::getId, orderId)
                .set(PurchaseOrder::getSourceQuotationId, quotationId)
                .set(PurchaseOrder::getSourceQuotationNo, quotationNo));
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
        // 价税模式（M146）：留空 = 保留原口径（不是改回含税），显式传才切换
        if (req.getTaxMode() != null) {
            order.setTaxMode(com.yichen.common.util.TaxMode.normalize(req.getTaxMode()));
        }
        // 驳回单修改后回到草稿
        if ("REJECTED".equals(order.getStatus())) {
            order.setStatus("DRAFT");
        }
        orderMapper.updateById(order);

        // 明细整体替换：先删旧明细，再插入新明细
        itemMapper.delete(new LambdaQueryWrapper<PurchaseOrderItem>().eq(PurchaseOrderItem::getOrderId, id));
        Long tenantId = order.getTenantId() != null ? order.getTenantId() : 1L;
        BigDecimal total = saveItems(id, tenantId, req.getItems(), order.getTaxMode());
        order.setTotalAmount(total);
        // updateById 跳 null：清空交期要显式 set
        LocalDate earliest = earliestDelivery(id);
        order.setDeliveryDate(earliest);
        orderMapper.updateById(order);
        if (earliest == null) {
            orderMapper.update(null, new LambdaUpdateWrapper<PurchaseOrder>()
                    .eq(PurchaseOrder::getId, id)
                    .set(PurchaseOrder::getDeliveryDate, null));
        }
        // paymentDays 允许为空（NULL = 用供应商账期），updateById 跳 null，必须显式 set（同坑 16）
        orderMapper.update(null, new LambdaUpdateWrapper<PurchaseOrder>()
                .eq(PurchaseOrder::getId, id)
                .set(PurchaseOrder::getPaymentDays, req.getPaymentDays()));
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

    /**
     * 提交：单据先落 SUBMITTED（审批在途也是这个状态，C1），再按规则起流程。
     *
     * <p>没有匹配规则时**不起流程、单据停在 SUBMITTED**，由有审核权限的人点「通过」直接落地——
     * 「提交」和「审核」始终是两个动作、两个人，提交人不能替审核人把单子批掉（C3）。</p>
     */
    @Transactional
    public void submit(Long id) {
        PurchaseOrder order = requireOrder(id);
        transition(order, "DRAFT", "REJECTED", "SUBMITTED");
        approvalEngine.start(BIZ, id, order.getDocNo(), order.getTotalAmount(),
                ApprovalBizType.SOURCE_MANUAL);
    }

    /**
     * 审批通过：有在途流程就完成我名下这一步（最后一步由回调落 {@link #markApproved(Long)}）；
     * 没有在途流程（该单据没配规则）就直接落地——这就是接入审批前的老路径。
     */
    @Transactional
    public void approve(Long id) {
        if (approvalEngine.findRunning(BIZ, id) != null) {
            approvalEngine.approve(BIZ, id, null);
        } else {
            markApproved(id);
        }
    }

    /** 驳回：意见必填，流程终止，由回调落 {@link #markRejected(Long, String)} */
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

    /** 审批链走完后的真实落地（改造前的 approve 方法体）。系统代审也走这里 */
    @Transactional
    public void markApproved(Long id) {
        PurchaseOrder order = requireOrder(id);
        transition(order, "SUBMITTED", "APPROVED");
        order.setAuditorId(currentUserId());
        order.setAuditTime(LocalDateTime.now());
        orderMapper.updateById(order);
    }

    @Transactional
    public void markRejected(Long id, String comment) {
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
        transition(order, "APPROVED", "SUBMITTED", "CLOSED");
        // 在途流程必须一起撤掉：否则待办里还挂着这张已作废的单（C14）
        approvalEngine.cancel(BIZ, id, "单据作废");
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

    /** 账期天数 0..365；0 = 现结。null 合法（= 用供应商账期） */
    private void validatePaymentDays(Integer days) {
        if (days != null && (days < 0 || days > 365)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "账期天数必须在 0~365 之间");
        }
    }

    private void validateRequest(PurchaseOrderRequest req) {
        // 价税模式只允许含税/不含税（M146，D10）
        try {
            com.yichen.common.util.TaxMode.normalize(req.getTaxMode());
        } catch (IllegalArgumentException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, e.getMessage());
        }
        if (req.getSupplierId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "供应商不能为空");
        }
        // M138 准入：停用/暂停采购在这里挡（错误码 30007/30008），不只是「在不在」
        supplierService.requirePurchasable(req.getSupplierId());
        validatePaymentDays(req.getPaymentDays());
        if (req.getItems() == null || req.getItems().isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "采购明细不能为空");
        }
        Set<String> seen = new HashSet<>();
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
            // 价可空（M136）：空 = 由后端按「协议 > 物料参考进价」取价并落 price_source；
            // 显式负数仍然拒绝（前端控件拦不住直接调接口）
            if (item.getPrice() != null && item.getPrice().compareTo(BigDecimal.ZERO) < 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "明细单价不能为负数");
            }
            // 税率（M144）：0~100%，允许 0（不征税/免税）；范围外的请求在入口就挡，
            // 不能让 TaxSplit 的 IllegalArgumentException 变成 500
            if (item.getTaxRate() != null
                    && (item.getTaxRate().signum() < 0 || item.getTaxRate().compareTo(BigDecimal.ONE) > 0)) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "明细税率必须在 0~1 之间（如 0.13 = 13%）");
            }
            // 同物料允许多行（不同交期）：请购单按需求日拆行转单时必然出现，
            // 只有「同物料 + 同交期」才算重复
            if (!seen.add(item.getMaterialId() + "@" + item.getDeliveryDate())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "同一物料同一交期不能重复出现多条明细");
            }
        }
    }

    /** 保存明细并计算总金额（数量*单价，4 位小数） */
    private BigDecimal saveItems(Long orderId, Long tenantId, List<PurchaseOrderRequest.Item> items,
                                 String taxMode) {
        BigDecimal total = BigDecimal.ZERO;
        PurchaseOrder order = orderMapper.selectById(orderId);
        LocalDate baseDate = order != null && order.getOrderDate() != null ? order.getOrderDate() : LocalDate.now();
        for (PurchaseOrderRequest.Item req : items) {
            PurchaseOrderItem item = new PurchaseOrderItem();
            item.setDeliveryDate(resolveDeliveryDate(req, baseDate));
            item.setOrderId(orderId);
            item.setMaterialId(req.getMaterialId());
            item.setQuantity(req.getQuantity());
            // 取价（M136，设计 D3/D6）：未传价 → 按「协议 > 物料参考进价」取并记来源；
            // 传了价 → 商务议价，记 MANUAL，但同样留协议价快照（事后能答「本来该是多少」）。
            // 无论走哪支都要算一次 quote：快照和来源都来自它，不能只在取价分支里查。
            var supplierId = order != null ? order.getSupplierId() : null;
            var quote = priceResolver.resolve(supplierId, req.getMaterialId(), baseDate);
            BigDecimal rate = req.getTaxRate();
            if (rate == null) {
                BaseMaterial mat = materialMapper.selectById(req.getMaterialId());
                rate = mat == null ? BigDecimal.ZERO : com.yichen.common.util.TaxSplit.rateOf(mat.getTaxRate());
            }
            boolean exclusive = com.yichen.common.util.TaxMode.isExclusive(taxMode);
            boolean manual = req.getPrice() != null;
            BigDecimal grossPrice = manual ? req.getPrice()
                    : (quote.getPrice() == null ? BigDecimal.ZERO : quote.getPrice());
            // D8：供应商协议 / 最近采购价 / 物料参考进价一律按含税维护，价外单据自动取价时倒算净单价
            BigDecimal price = exclusive && !manual
                    ? com.yichen.common.util.TaxSplit.of(grossPrice, rate).net()
                    : grossPrice;
            item.setPriceSource(manual ? PurchasePriceQuoteView.MANUAL : quote.getSource());
            item.setAgreementId(quote.getAgreementId());
            item.setAgreementPrice(quote.getAgreementPrice());
            item.setPrice(price);
            // 金额口径（M146）：价内时 qty × price 就是含税合计；价外时它是净额，合计由 净额 + 税额 得出
            BigDecimal entryAmount = req.getQuantity().multiply(price);
            com.yichen.common.util.TaxSplit.Split taxSplit = exclusive
                    ? com.yichen.common.util.TaxSplit.ofExclusive(entryAmount, rate)
                    : com.yichen.common.util.TaxSplit.of(entryAmount, rate);
            // amount 在任何口径下都是价税合计（D1）
            item.setAmount(exclusive ? taxSplit.net().add(taxSplit.tax()) : entryAmount);
            item.setTaxRate(rate);
            item.setTaxMode(taxMode);
            item.setNetAmount(taxSplit.net());
            item.setTaxAmount(taxSplit.tax());
            item.setRemark(req.getRemark());
            item.setRowStatus("NORMAL");
            itemMapper.insert(item);
            total = total.add(item.getAmount());
        }
        return total;
    }

    /** 行交期：显式优先，否则订单日期 + 物料采购提前期（未维护则留空，不造假） */
    private LocalDate resolveDeliveryDate(PurchaseOrderRequest.Item req, LocalDate baseDate) {
        if (req.getDeliveryDate() != null) {
            return req.getDeliveryDate();
        }
        BaseMaterial material = materialMapper.selectById(req.getMaterialId());
        if (material != null && material.getLeadTimeDays() != null && material.getLeadTimeDays() > 0) {
            return baseDate.plusDays(material.getLeadTimeDays());
        }
        return null;
    }

    /** 头级交期 = 明细最早非空交期 */
    private LocalDate earliestDelivery(Long orderId) {
        return listItems(orderId).stream().map(PurchaseOrderItem::getDeliveryDate)
                .filter(java.util.Objects::nonNull).min(LocalDate::compareTo).orElse(null);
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
