package com.yichen.purchase.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.ApprovalBizType;
import com.yichen.framework.config.TenantContext;
import com.yichen.workflow.service.ApprovalEngine;
import com.yichen.purchase.dto.PurchaseOrderRequest;
import com.yichen.purchase.dto.PurchaseRequisitionRequest;
import com.yichen.purchase.dto.RequisitionConvertRequest;
import com.yichen.purchase.dto.PurchaseRequisitionResponse;
import com.yichen.purchase.entity.PurchaseOrder;
import com.yichen.purchase.entity.PurchaseRequisition;
import com.yichen.purchase.entity.PurchaseRequisitionItem;
import com.yichen.purchase.mapper.PurchaseRequisitionItemMapper;
import com.yichen.purchase.mapper.PurchaseRequisitionMapper;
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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 采购申请（请购单）服务：对标 SAP 采购申请 EBAN。
 *
 * <p>和采购订单的分工：请购回答「要不要买、要多少」（需求方提、生产/部门经理批），
 * 采购订单回答「向谁买、什么价」（采购提、采购经理批）。请购单本身不带供应商，
 * 转采购订单时才指定。
 */
@Service
@RequiredArgsConstructor
public class PurchaseRequisitionService {

    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    private static final String DRAFT = "DRAFT";
    private static final String SUBMITTED = "SUBMITTED";
    private static final String APPROVED = "APPROVED";
    private static final String REJECTED = "REJECTED";
    private static final String CONVERTED = "CONVERTED";
    private static final String CLOSED = "CLOSED";

    private final PurchaseRequisitionMapper requisitionMapper;
    private final PurchaseRequisitionItemMapper itemMapper;
    private final BaseMaterialMapper materialMapper;
    private final BaseSupplierMapper supplierMapper;
    private final PurchaseOrderService purchaseOrderService;
    private final ApprovalEngine approvalEngine;

    private static final String BIZ = ApprovalBizType.PURCHASE_REQUISITION;

    public IPage<PurchaseRequisition> page(long pageNum, long pageSize, String keyword,
                                           String status, String sourceType,
                                           LocalDate deliveryFrom, LocalDate deliveryTo,
                                           Boolean noDelivery) {
        LambdaQueryWrapper<PurchaseRequisition> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            wrapper.and(w -> w.like(PurchaseRequisition::getDocNo, keyword)
                    .or().like(PurchaseRequisition::getExternalNo, keyword));
        }
        if (StringUtils.hasText(status)) {
            wrapper.eq(PurchaseRequisition::getStatus, status);
        }
        if (StringUtils.hasText(sourceType)) {
            wrapper.eq(PurchaseRequisition::getSourceType, sourceType);
        }
        // 交期筛选走明细子查询（头表没有交期列，requestDate 是申请日、不是到货日）；
        // 用 apply + {n} 占位，日期以参数绑定传下去，不拼字符串
        if (Boolean.TRUE.equals(noDelivery)) {
            wrapper.notInSql(PurchaseRequisition::getId,
                    "SELECT requisition_id FROM pur_requisition_item "
                            + "WHERE deleted = FALSE AND delivery_date IS NOT NULL");
        } else if (deliveryFrom != null && deliveryTo != null) {
            wrapper.apply("id IN (SELECT requisition_id FROM pur_requisition_item "
                    + "WHERE deleted = FALSE AND delivery_date BETWEEN {0} AND {1})",
                    deliveryFrom, deliveryTo);
        } else if (deliveryFrom != null) {
            wrapper.apply("id IN (SELECT requisition_id FROM pur_requisition_item "
                    + "WHERE deleted = FALSE AND delivery_date >= {0})", deliveryFrom);
        } else if (deliveryTo != null) {
            wrapper.apply("id IN (SELECT requisition_id FROM pur_requisition_item "
                    + "WHERE deleted = FALSE AND delivery_date <= {0})", deliveryTo);
        }
        wrapper.orderByDesc(PurchaseRequisition::getCreatedTime).orderByDesc(PurchaseRequisition::getId);
        IPage<PurchaseRequisition> page = requisitionMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
        fillEarliestDelivery(page.getRecords());
        return page;
    }

    /** 回填明细最早到货日：一次 in 查询，别做 N+1（M12-I 同款做法） */
    private void fillEarliestDelivery(List<PurchaseRequisition> records) {
        if (records == null || records.isEmpty()) {
            return;
        }
        List<Long> ids = records.stream().map(PurchaseRequisition::getId).toList();
        List<PurchaseRequisitionItem> items = itemMapper.selectList(
                new LambdaQueryWrapper<PurchaseRequisitionItem>()
                        .select(PurchaseRequisitionItem::getRequisitionId,
                                PurchaseRequisitionItem::getDeliveryDate)
                        .in(PurchaseRequisitionItem::getRequisitionId, ids)
                        .isNotNull(PurchaseRequisitionItem::getDeliveryDate));
        Map<Long, LocalDate> earliest = new HashMap<>();
        for (PurchaseRequisitionItem item : items) {
            earliest.merge(item.getRequisitionId(), item.getDeliveryDate(),
                    (a, b) -> a.isBefore(b) ? a : b);
        }
        for (PurchaseRequisition requisition : records) {
            requisition.setEarliestDeliveryDate(earliest.get(requisition.getId()));
        }
    }

    public PurchaseRequisitionResponse detail(Long id) {
        PurchaseRequisition requisition = requireRequisition(id);
        List<PurchaseRequisitionItem> items = listItems(id);
        PurchaseRequisitionResponse resp = PurchaseRequisitionResponse.of(requisition, items, loadMaterials(items));
        // 头级「最早到货日」在详情里也要有：转 PO 前的交期核对就靠它
        fillEarliestDelivery(List.of(requisition));
        return resp;
    }

    /** 人工建单：草稿，记录请购人 */
    @Transactional
    public PurchaseRequisition create(PurchaseRequisitionRequest req) {
        return createInternal(req, "MANUAL", null, DRAFT);
    }

    /**
     * 开放平台 / 系统推送：直接进审批队列（调用方是系统不是人，草稿没有意义）。
     *
     * <p>与手工提交走同一条审批链：命中 EXTERNAL/ALL 规则的进流程等人工审，
     * 没有匹配规则就直接通过——MES 侧靠返回的 status 区分（设计文档 §7.2）。</p>
     */
    @Transactional
    public PurchaseRequisition createFromSystem(PurchaseRequisitionRequest req, String externalNo) {
        PurchaseRequisition requisition = createInternal(req, "MES", externalNo, SUBMITTED);
        // 命中 EXTERNAL/ALL 规则就进流程；没配规则则停在 SUBMITTED 等人工审核（与接入审批前一致）
        approvalEngine.start(BIZ, requisition.getId(), requisition.getDocNo(),
                requisition.getTotalAmount(), ApprovalBizType.SOURCE_EXTERNAL);
        return requisition;
    }

    private PurchaseRequisition createInternal(PurchaseRequisitionRequest req, String sourceType,
                                               String externalNo, String status) {
        validateRequest(req);
        Long tenantId = TenantContext.getTenantId() == null ? 1L : TenantContext.getTenantId();

        PurchaseRequisition requisition = new PurchaseRequisition();
        requisition.setSourceType(sourceType);
        requisition.setExternalNo(externalNo);
        requisition.setRequestDate(req.getRequestDate() == null ? LocalDate.now() : req.getRequestDate());
        requisition.setRequestedBy("MANUAL".equals(sourceType) ? currentUserId() : null);
        requisition.setRemark(req.getRemark());
        requisition.setStatus(status);
        requisition.setDocNo(generateDocNo());
        requisition.setTotalAmount(BigDecimal.ZERO);
        requisitionMapper.insert(requisition);

        BigDecimal total = saveItems(requisition, req.getItems());
        requisition.setTotalAmount(total);
        requisitionMapper.updateById(requisition);
        return requisition;
    }

    @Transactional
    public PurchaseRequisitionResponse update(Long id, PurchaseRequisitionRequest req) {
        validateRequest(req);
        PurchaseRequisition requisition = requireRequisition(id);
        if (!DRAFT.equals(requisition.getStatus()) && !REJECTED.equals(requisition.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有草稿/被驳回的请购单才能修改");
        }
        requisition.setRequestDate(req.getRequestDate() == null
                ? requisition.getRequestDate() : req.getRequestDate());
        requisition.setRemark(req.getRemark());
        if (REJECTED.equals(requisition.getStatus())) {
            // 驳回单改完回草稿，并清掉上次的审核痕迹
            requisition.setStatus(DRAFT);
            requisition.setAuditorId(null);
            requisition.setAuditTime(null);
        }
        requisitionMapper.updateById(requisition);
        requisitionMapper.update(null, new LambdaUpdateWrapper<PurchaseRequisition>()
                .eq(PurchaseRequisition::getId, id)
                .set(PurchaseRequisition::getAuditorId, null)
                .set(PurchaseRequisition::getAuditTime, null));

        itemMapper.delete(new LambdaQueryWrapper<PurchaseRequisitionItem>()
                .eq(PurchaseRequisitionItem::getRequisitionId, id));
        BigDecimal total = saveItems(requisition, req.getItems());
        requisition.setTotalAmount(total);
        requisitionMapper.updateById(requisition);
        return detail(id);
    }

    @Transactional
    public void delete(Long id) {
        PurchaseRequisition requisition = requireRequisition(id);
        // 未进入流程的脏单才允许物理删除：草稿，或已驳回（尚未回草稿重新编辑）
        if (!DRAFT.equals(requisition.getStatus()) && !REJECTED.equals(requisition.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "单据状态为 " + requisition.getStatus() + "，只有草稿/被驳回的请购单才能删除");
        }
        itemMapper.delete(new LambdaQueryWrapper<PurchaseRequisitionItem>()
                .eq(PurchaseRequisitionItem::getRequisitionId, id));
        requisitionMapper.deleteById(id);
    }

    /** 提交：先落 SUBMITTED 再按规则起流程；无匹配规则则停在 SUBMITTED 等人工审核（C1/C3） */
    @Transactional
    public void submit(Long id) {
        PurchaseRequisition requisition = requireRequisition(id);
        if (!DRAFT.equals(requisition.getStatus()) && !REJECTED.equals(requisition.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "单据状态为 " + requisition.getStatus() + "，不允许提交");
        }
        if (listItems(id).isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请购明细不能为空");
        }
        requisition.setStatus(SUBMITTED);
        requisitionMapper.updateById(requisition);
        approvalEngine.start(BIZ, id, requisition.getDocNo(), requisition.getTotalAmount(),
                sourceOf(requisition));
    }

    /** 审批通过：有在途流程就完成我这一步，没有（未配规则）就直接落地 */
    @Transactional
    public void approve(Long id) {
        if (approvalEngine.findRunning(BIZ, id) != null) {
            approvalEngine.approve(BIZ, id, null);
        } else {
            markApproved(id);
        }
    }

    /** 驳回：意见必填 */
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

    /** 审批链走完后的真实落地（改造前的 approve 方法体） */
    @Transactional
    public void markApproved(Long id) {
        PurchaseRequisition requisition = requireRequisition(id);
        requireStatus(requisition, SUBMITTED);
        requisition.setStatus(APPROVED);
        requisition.setAuditorId(currentUserId());
        requisition.setAuditTime(LocalDateTime.now());
        requisitionMapper.updateById(requisition);
    }

    @Transactional
    public void markRejected(Long id, String comment) {
        PurchaseRequisition requisition = requireRequisition(id);
        requireStatus(requisition, SUBMITTED);
        requisition.setStatus(REJECTED);
        requisition.setAuditorId(currentUserId());
        requisition.setAuditTime(LocalDateTime.now());
        requisitionMapper.updateById(requisition);
    }

    /** 来源按单据自身的 sourceType 判定：MES 推送的请购单和手工单可以配不同的规则（C4） */
    private String sourceOf(PurchaseRequisition requisition) {
        return "MANUAL".equals(requisition.getSourceType())
                ? ApprovalBizType.SOURCE_MANUAL : ApprovalBizType.SOURCE_EXTERNAL;
    }

    /** 驳回回草稿：清空审核痕迹，便于重新编辑 */
    @Transactional
    public void reopen(Long id) {
        PurchaseRequisition requisition = requireRequisition(id);
        requireStatus(requisition, REJECTED);
        requisitionMapper.update(null, new LambdaUpdateWrapper<PurchaseRequisition>()
                .eq(PurchaseRequisition::getId, id)
                .set(PurchaseRequisition::getStatus, DRAFT)
                .set(PurchaseRequisition::getAuditorId, null)
                .set(PurchaseRequisition::getAuditTime, null));
    }

    /**
     * 转采购订单：请购单不带供应商，这里才指定。不传行 = 各行剩余量全转。
     * 单价：行上建议单价 → 物料采购价 → 0。
     */
    @Transactional
    public PurchaseOrder convert(Long id, Long supplierId) {
        return convert(id, supplierId, null);
    }

    /** 部分转单：只把指定行的指定数量转成采购订单，剩余量下次还能再转 */
    @Transactional
    public PurchaseOrder convert(Long id, Long supplierId, List<RequisitionConvertRequest.Line> requested) {
        PurchaseRequisition requisition = requireRequisition(id);
        requireStatus(requisition, APPROVED);
        List<PurchaseRequisitionItem> items = requireItems(id);
        Map<Long, BigDecimal> picked = pickLines(items, requested);
        PurchaseOrder order = createOrder(requisition, supplierId, items, picked);
        applyConverted(requisition, List.of(order), picked);
        return order;
    }

    /**
     * 按物料默认供应商自动转单（对标 SAP ME59N）：一张采购订单只能有一个供应商，
     * 因此按默认供应商分组拆成多张 PO。任一行没有默认供应商就整体拒绝——
     * 少买比报错更难发现，宁可让采购先补主数据。
     *
     * <p>不传行 = 各物料全部剩余量；传了行 = 只转这些行的这些数量，剩余量留待下次。
     */
    @Transactional
    public List<PurchaseOrder> convertAuto(Long id) {
        return convertAuto(id, null);
    }

    @Transactional
    public List<PurchaseOrder> convertAuto(Long id, List<RequisitionConvertRequest.Line> requested) {
        PurchaseRequisition requisition = requireRequisition(id);
        requireStatus(requisition, APPROVED);
        List<PurchaseRequisitionItem> items = requireItems(id);
        Map<Long, BigDecimal> picked = pickLines(items, requested);

        Map<Long, BaseMaterial> materials = items.stream()
                .filter(line -> picked.containsKey(line.getId()))
                .map(PurchaseRequisitionItem::getMaterialId)
                .distinct()
                .map(materialMapper::selectById)
                .filter(m -> m != null)
                .collect(Collectors.toMap(BaseMaterial::getId, Function.identity()));

        Map<Long, List<PurchaseRequisitionItem>> groups = new LinkedHashMap<>();
        for (PurchaseRequisitionItem line : items) {
            if (!picked.containsKey(line.getId())) {
                continue;
            }
            BaseMaterial material = materials.get(line.getMaterialId());
            if (material == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "物料 " + line.getMaterialId() + " 不存在，无法自动转单");
            }
            if (material.getDefaultSupplierId() == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "物料 " + material.getCode() + " 未维护默认供应商，请先在物料档案维护，或用「转采购订单」指定供应商");
            }
            groups.computeIfAbsent(material.getDefaultSupplierId(), k -> new ArrayList<>()).add(line);
        }

        List<PurchaseOrder> orders = new ArrayList<>();
        for (Map.Entry<Long, List<PurchaseRequisitionItem>> entry : groups.entrySet()) {
            orders.add(createOrder(requisition, entry.getKey(), items, picked, entry.getValue()));
        }
        applyConverted(requisition, orders, picked);
        return orders;
    }

    /**
     * 决定这一次转哪些行、每行转多少：
     * 没传行 = 所有还有剩余量的行，各自剩余量全转；传了行 = 逐行校验（属于本单 / 大于 0 / 不超剩余量）。
     */
    private Map<Long, BigDecimal> pickLines(List<PurchaseRequisitionItem> items,
                                            List<RequisitionConvertRequest.Line> requested) {
        Map<Long, PurchaseRequisitionItem> byId = items.stream()
                .collect(Collectors.toMap(PurchaseRequisitionItem::getId, Function.identity(), (a, b) -> a));
        Map<Long, BigDecimal> picked = new LinkedHashMap<>();
        if (requested == null || requested.isEmpty()) {
            for (PurchaseRequisitionItem line : items) {
                BigDecimal remaining = remainingQty(line);
                if (remaining.compareTo(BigDecimal.ZERO) > 0) {
                    picked.put(line.getId(), remaining);
                }
            }
            if (picked.isEmpty()) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "没有可转的剩余数量（可能已全部转单）");
            }
            return picked;
        }
        for (RequisitionConvertRequest.Line req : requested) {
            if (req.getItemId() == null || req.getQuantity() == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "转单明细必须指定行与数量");
            }
            PurchaseRequisitionItem line = byId.get(req.getItemId());
            if (line == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "明细行不属于该请购单: " + req.getItemId());
            }
            if (picked.containsKey(line.getId())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "同一明细行不能重复转单: 行 " + line.getLineNo());
            }
            if (req.getQuantity().compareTo(BigDecimal.ZERO) <= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "行 " + line.getLineNo() + " 转单数量必须大于 0");
            }
            BigDecimal remaining = remainingQty(line);
            if (req.getQuantity().compareTo(remaining) > 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "行 " + line.getLineNo() + " 剩余 " + remaining.stripTrailingZeros().toPlainString()
                                + "，不允许转 " + req.getQuantity().stripTrailingZeros().toPlainString());
            }
            picked.put(line.getId(), req.getQuantity());
        }
        if (picked.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "没有可转的剩余数量（可能已全部转单）");
        }
        return picked;
    }

    private BigDecimal remainingQty(PurchaseRequisitionItem line) {
        BigDecimal quantity = line.getQuantity() == null ? BigDecimal.ZERO : line.getQuantity();
        BigDecimal converted = line.getConvertedQty() == null ? BigDecimal.ZERO : line.getConvertedQty();
        return quantity.subtract(converted);
    }

    private List<PurchaseRequisitionItem> requireItems(Long id) {
        List<PurchaseRequisitionItem> items = listItems(id);
        if (items.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请购明细不能为空");
        }
        return items;
    }

    /** 一张 PO 一个供应商：数量取本次转单数量，单价 行上建议单价 → 物料采购价 → 0 */
    private PurchaseOrder createOrder(PurchaseRequisition requisition, Long supplierId,
                                      List<PurchaseRequisitionItem> items, Map<Long, BigDecimal> picked) {
        return createOrder(requisition, supplierId, items, picked, items);
    }

    private PurchaseOrder createOrder(PurchaseRequisition requisition, Long supplierId,
                                      List<PurchaseRequisitionItem> items, Map<Long, BigDecimal> picked,
                                      List<PurchaseRequisitionItem> lines) {
        if (supplierId == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "转采购订单必须指定供应商");
        }
        if (supplierMapper.selectById(supplierId) == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "供应商不存在或未启用");
        }
        PurchaseOrderRequest orderReq = new PurchaseOrderRequest();
        orderReq.setSupplierId(supplierId);
        orderReq.setOrderDate(LocalDate.now());
        orderReq.setRemark("由请购单 " + requisition.getDocNo() + " 转入");
        List<PurchaseOrderRequest.Item> orderItems = new ArrayList<>();
        for (PurchaseRequisitionItem line : lines) {
            BigDecimal qty = picked.get(line.getId());
            if (qty == null || qty.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            PurchaseOrderRequest.Item orderItem = new PurchaseOrderRequest.Item();
            orderItem.setMaterialId(line.getMaterialId());
            orderItem.setQuantity(qty);
            // M24-F：需求到货日带到 PO 行；PO 侧 resolveDeliveryDate 是「显式优先 → 否则订单日+提前期」，
            // 所以这里给了就覆盖默认值。PR 没填则保持 null，由默认规则推算。
            orderItem.setDeliveryDate(line.getDeliveryDate());
            orderItem.setPrice(resolvePrice(line));
            orderItem.setRemark(line.getRemark());
            orderItems.add(orderItem);
        }
        if (orderItems.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "本次没有可转的明细行");
        }
        orderReq.setItems(orderItems);
        return purchaseOrderService.create(orderReq, requisition.getId(), requisition.getDocNo());
    }

    /**
     * 落转单结果：行级累加已转量，头级回链（首张兼容旧查询 + 单号串追加去重）。
     * 全部行转满才是 CONVERTED，否则保持 APPROVED 允许继续转剩余量。
     */
    private void applyConverted(PurchaseRequisition requisition, List<PurchaseOrder> orders,
                                Map<Long, BigDecimal> picked) {
        for (Map.Entry<Long, BigDecimal> entry : picked.entrySet()) {
            PurchaseRequisitionItem line = itemMapper.selectById(entry.getKey());
            if (line == null) {
                continue;
            }
            BigDecimal converted = line.getConvertedQty() == null ? BigDecimal.ZERO : line.getConvertedQty();
            line.setConvertedQty(converted.add(entry.getValue()));
            // updateById 带 version 乐观锁：同一行并发转单时后者直接失败，不会双倍转出
            itemMapper.updateById(line);
        }
        List<String> docNos = new ArrayList<>();
        if (StringUtils.hasText(requisition.getConvertedOrderNos())) {
            for (String docNo : requisition.getConvertedOrderNos().split(",")) {
                if (StringUtils.hasText(docNo)) {
                    docNos.add(docNo.trim());
                }
            }
        }
        for (PurchaseOrder order : orders) {
            if (!docNos.contains(order.getDocNo())) {
                docNos.add(order.getDocNo());
            }
        }
        if (requisition.getConvertedOrderId() == null) {
            requisition.setConvertedOrderId(orders.get(0).getId());
            requisition.setConvertedOrderNo(orders.get(0).getDocNo());
        }
        requisition.setConvertedOrderNos(String.join(",", docNos));
        requisition.setConvertTime(LocalDateTime.now());
        boolean allConverted = listItems(requisition.getId()).stream()
                .allMatch(line -> remainingQty(line).compareTo(BigDecimal.ZERO) <= 0);
        requisition.setStatus(allConverted ? CONVERTED : APPROVED);
        requisitionMapper.updateById(requisition);
    }

    /**
     * 作废/关闭：对标 SAP PR 的删除标记与用友/金蝶的关闭——只要没形成采购承诺或已转单，
     * 都允许关闭；草稿直接删除、驳回单先回草稿或直接删除，不做「关闭」这个中间态。
     */
    @Transactional
    public void close(Long id) {
        PurchaseRequisition requisition = requireRequisition(id);
        String status = requisition.getStatus();
        if (CLOSED.equals(status)) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "该请购单已关闭，无需重复操作");
        }
        if (DRAFT.equals(status)) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "草稿状态的请购单请直接删除");
        }
        if (REJECTED.equals(status)) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "被驳回的请购单请先回草稿或直接删除");
        }
        if (!SUBMITTED.equals(status) && !APPROVED.equals(status) && !CONVERTED.equals(status)) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "单据状态为 " + status + "，不允许关闭");
        }
        requisition.setStatus(CLOSED);
        requisitionMapper.updateById(requisition);
        approvalEngine.cancel(BIZ, id, "单据作废");
    }

    // ---------------------------------------------------------------- 内部

    private BigDecimal resolvePrice(PurchaseRequisitionItem line) {
        if (line.getPrice() != null && line.getPrice().compareTo(BigDecimal.ZERO) > 0) {
            return line.getPrice();
        }
        BaseMaterial material = materialMapper.selectById(line.getMaterialId());
        if (material != null && material.getPurchasePrice() != null
                && material.getPurchasePrice().compareTo(BigDecimal.ZERO) > 0) {
            return material.getPurchasePrice();
        }
        return BigDecimal.ZERO;
    }

    private void validateRequest(PurchaseRequisitionRequest req) {
        if (req == null || req.getItems() == null || req.getItems().isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请购明细不能为空");
        }
        Set<String> seen = new HashSet<>();
        for (PurchaseRequisitionRequest.Item item : req.getItems()) {
            if (item.getMaterialId() == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "明细物料不能为空");
            }
            if (materialMapper.selectById(item.getMaterialId()) == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "物料不存在: " + item.getMaterialId());
            }
            if (item.getQuantity() == null || item.getQuantity().compareTo(BigDecimal.ZERO) <= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "明细数量必须大于 0");
            }
            if (item.getPrice() != null && item.getPrice().compareTo(BigDecimal.ZERO) < 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "明细单价不能为负数");
            }
            // 同物料允许多行（不同需求到货日是正常业务：MES 按需求日拆行推单），
            // 只有「同物料 + 同到货日」才是真重复——合并后信息量为零
            if (!seen.add(item.getMaterialId() + "@" + item.getDeliveryDate())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "同一物料同一需求到货日不能重复出现多条明细");
            }
        }
    }

    private BigDecimal saveItems(PurchaseRequisition requisition, List<PurchaseRequisitionRequest.Item> items) {
        BigDecimal total = BigDecimal.ZERO;
        int lineNo = 1;
        for (PurchaseRequisitionRequest.Item req : items) {
            BigDecimal price = req.getPrice() == null ? BigDecimal.ZERO : req.getPrice();
            PurchaseRequisitionItem item = new PurchaseRequisitionItem();
            item.setRequisitionId(requisition.getId());
            item.setLineNo(lineNo++);
            item.setMaterialId(req.getMaterialId());
            item.setQuantity(req.getQuantity());
            item.setDeliveryDate(req.getDeliveryDate());
            item.setPrice(price);
            item.setAmount(req.getQuantity().multiply(price));
            item.setRemark(req.getRemark());
            itemMapper.insert(item);
            total = total.add(item.getAmount());
        }
        return total;
    }

    private List<PurchaseRequisitionItem> listItems(Long requisitionId) {
        return itemMapper.selectList(new LambdaQueryWrapper<PurchaseRequisitionItem>()
                .eq(PurchaseRequisitionItem::getRequisitionId, requisitionId)
                .orderByAsc(PurchaseRequisitionItem::getLineNo));
    }

    private List<PurchaseRequisitionResponse.MaterialView> loadMaterials(List<PurchaseRequisitionItem> items) {
        if (items.isEmpty()) {
            return List.of();
        }
        Set<Long> ids = items.stream().map(PurchaseRequisitionItem::getMaterialId)
                .collect(Collectors.toSet());
        Map<Long, BaseMaterial> byId = materialMapper.selectBatchIds(ids).stream()
                .collect(Collectors.toMap(BaseMaterial::getId, Function.identity(), (a, b) -> a));
        List<PurchaseRequisitionResponse.MaterialView> views = new ArrayList<>();
        for (Long id : ids) {
            BaseMaterial material = byId.get(id);
            if (material == null) {
                continue;
            }
            PurchaseRequisitionResponse.MaterialView view = new PurchaseRequisitionResponse.MaterialView();
            view.setId(id);
            view.setCode(material.getCode());
            view.setName(material.getName());
            view.setUnit(material.getUnit());
            views.add(view);
        }
        return views;
    }

    private PurchaseRequisition requireRequisition(Long id) {
        PurchaseRequisition requisition = id == null ? null : requisitionMapper.selectById(id);
        if (requisition == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "请购单不存在");
        }
        return requisition;
    }

    private void requireStatus(PurchaseRequisition requisition, String expected) {
        if (!expected.equals(requisition.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "单据状态为 " + requisition.getStatus() + "，当前操作要求 " + expected);
        }
    }

    private Long currentUserId() {
        try {
            Object principal = SecurityContextHolder.getContext().getAuthentication() == null
                    ? null : SecurityContextHolder.getContext().getAuthentication().getPrincipal();
            if (principal instanceof Long value) {
                return value;
            }
            if (principal instanceof String text && StringUtils.hasText(text)) {
                return Long.valueOf(text);
            }
        } catch (Exception ignored) {
            // 开放平台调用没有登录态：请购人留空，来源用 source_type 区分
        }
        return null;
    }

    /** 单号：PR + yyyyMMdd + 3 位流水（与 PO 一致） */
    private String generateDocNo() {
        String prefix = "PR" + LocalDate.now().format(DOC_DATE_FMT) + "-";
        // 必须含已逻辑删除的单据：唯一索引 (tenant_id, doc_no) 不区分 deleted
        String maxDocNo = requisitionMapper.selectMaxDocNoIncludeDeleted(prefix);
        int seq = 1;
        if (maxDocNo != null) {
            try {
                seq = Integer.parseInt(maxDocNo.substring(prefix.length())) + 1;
            } catch (NumberFormatException ignored) {
            }
        }
        return prefix + String.format("%03d", seq);
    }
}
