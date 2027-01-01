package com.yichen.purchase.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.base.service.SupplierService;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.ApprovalBizType;
import com.yichen.purchase.dto.PurchaseOrderRequest;
import com.yichen.purchase.dto.PurchaseQuotationRequest;
import com.yichen.purchase.dto.PurchaseQuotationResponse;
import com.yichen.purchase.dto.QuotationCompareRow;
import com.yichen.purchase.dto.QuotationConvertRequest;
import com.yichen.purchase.dto.QuotationConvertResponse;
import com.yichen.purchase.entity.PurchaseOrder;
import com.yichen.purchase.entity.PurchaseQuotation;
import com.yichen.purchase.entity.PurchaseQuotationItem;
import com.yichen.purchase.mapper.PurchaseQuotationItemMapper;
import com.yichen.purchase.mapper.PurchaseQuotationMapper;
import com.yichen.workflow.service.ApprovalEngine;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 采购报价单（M49）。
 *
 * <p>报价不是承诺——它不进在途（在途 = 已审核未收货 PO 差额 + 未转单 PR 量两段）、不碰库存、
 * 不出应付与凭证、不进 MRP 供给池。全生命周期只有两件事：单据状态流转 + 明细价格。
 * 采购员选定供应商后 {@code convert} 生成**草稿**采购订单（走订单自己的提交/审批链，不绕过）。</p>
 *
 * <p><b>与 M48 销售报价单的三处刻意不同</b>（docs/purchase-quotation-design.md §4.3）：
 * ① 明细去重键是「物料 + 交期」而不是物料级——采购订单的校验就是 {@code materialId@deliveryDate}
 * （M24-F 为「请购拆行转单」改的），报价单作为源单必须不比目标单宽松，否则同物料分两批到货录不进来；
 * ② 一个供应商而非一个客户；③ 多一个横向比价只读方法 {@link #compare}。</p>
 *
 * <p>金额口径与 M48 完全一致：{@code unitPrice = price × (1 - discountRate/100)}（4 位 HALF_UP），
 * {@code amount = unitPrice × quantity}（4 位 HALF_UP）。转单把 {@code unitPrice} 原样写进
 * 订单行 {@code price}，因此「报价单金额 ≡ 转单后订单金额」恒等。</p>
 */
@Service
@RequiredArgsConstructor
public class PurchaseQuotationService {

    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final BigDecimal HUNDRED = new BigDecimal("100");
    private static final String BIZ = ApprovalBizType.PURCHASE_QUOTATION;

    private static final String STATUS_DRAFT = "DRAFT";
    private static final String STATUS_SUBMITTED = "SUBMITTED";
    private static final String STATUS_APPROVED = "APPROVED";
    private static final String STATUS_REJECTED = "REJECTED";
    private static final String STATUS_CONVERTED = "CONVERTED";
    private static final String STATUS_CLOSED = "CLOSED";

    /** 比价默认返回条数 / 上限 */
    private static final int COMPARE_DEFAULT_LIMIT = 20;
    private static final int COMPARE_MAX_LIMIT = 100;

    private final PurchaseQuotationMapper quotationMapper;
    private final PurchaseQuotationItemMapper itemMapper;
    private final PurchaseOrderService orderService;
    private final BaseSupplierMapper supplierMapper;
    /** 供应商准入（M138） */
    private final SupplierService supplierService;
    private final BaseMaterialMapper materialMapper;
    private final ApprovalEngine approvalEngine;

    // ---------------- 查询 ----------------

    public IPage<PurchaseQuotation> page(long pageNum, long pageSize, String keyword, String status,
                                         Boolean onlyOpen, Boolean onlyExpired, Long supplierId) {
        LambdaQueryWrapper<PurchaseQuotation> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            wrapper.and(w -> w.like(PurchaseQuotation::getDocNo, keyword)
                    .or().like(PurchaseQuotation::getSourceRequisitionNo, keyword));
        }
        if (StringUtils.hasText(status)) {
            wrapper.eq(PurchaseQuotation::getStatus, status);
        }
        if (supplierId != null) {
            wrapper.eq(PurchaseQuotation::getSupplierId, supplierId);
        }
        // 未结 = 还没转成订单也还没作废：采购日常追的就是这批
        if (Boolean.TRUE.equals(onlyOpen)) {
            wrapper.notIn(PurchaseQuotation::getStatus, List.of(STATUS_CONVERTED, STATUS_CLOSED));
        }
        // 已过期 = 有效期已过且状态未结（结案的单过期没有意义）
        if (Boolean.TRUE.equals(onlyExpired)) {
            wrapper.lt(PurchaseQuotation::getValidUntil, LocalDate.now())
                    .in(PurchaseQuotation::getStatus,
                            List.of(STATUS_DRAFT, STATUS_SUBMITTED, STATUS_APPROVED, STATUS_REJECTED));
        }
        wrapper.orderByDesc(PurchaseQuotation::getCreatedTime);
        IPage<PurchaseQuotation> page = quotationMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
        fillExpired(page.getRecords());
        fillSupplierNames(page.getRecords());
        return page;
    }

    public PurchaseQuotationResponse detail(Long id) {
        PurchaseQuotation quotation = requireQuotation(id);
        fillExpired(List.of(quotation));
        // 详情与列表口径一致：都回填供应商名，否则前端详情抽屉只能显示供应商 id
        fillSupplierNames(List.of(quotation));
        return PurchaseQuotationResponse.of(quotation, listItems(id));
    }

    /**
     * 比价：同一物料、多个供应商的横向对比（M49 的核心价值点）。
     *
     * <p>终态（{@code CONVERTED} / {@code CLOSED}）永远不参与比价——已成交或已作废的价格
     * 不是「可参考的报价」。{@code validOnly=true}（默认）只回已批准且未过期的；
     * {@code false} 时放宽到草稿与在审，便于报价刚录进来先看横向水平。</p>
     */
    public List<QuotationCompareRow> compare(Long materialId, Boolean validOnly, Integer limit) {
        if (materialId == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "比价必须指定物料");
        }
        int size = limit == null || limit <= 0 ? COMPARE_DEFAULT_LIMIT : Math.min(limit, COMPARE_MAX_LIMIT);
        boolean onlyValid = validOnly == null || validOnly;

        LambdaQueryWrapper<PurchaseQuotation> headWrapper = new LambdaQueryWrapper<>();
        headWrapper.notIn(PurchaseQuotation::getStatus, List.of(STATUS_CONVERTED, STATUS_CLOSED));
        if (onlyValid) {
            headWrapper.eq(PurchaseQuotation::getStatus, STATUS_APPROVED);
        } else {
            headWrapper.in(PurchaseQuotation::getStatus,
                    List.of(STATUS_DRAFT, STATUS_SUBMITTED, STATUS_APPROVED));
        }
        // 未过期判定放在 SQL 里做，避免先取 N 张再内存过滤导致 limit 截断错位
        headWrapper.and(w -> w.isNull(PurchaseQuotation::getValidUntil)
                .or().ge(PurchaseQuotation::getValidUntil, LocalDate.now()));
        List<PurchaseQuotation> heads = quotationMapper.selectList(headWrapper);
        if (heads.isEmpty()) {
            return List.of();
        }

        Map<Long, PurchaseQuotation> headById = new HashMap<>();
        for (PurchaseQuotation h : heads) {
            headById.put(h.getId(), h);
        }

        List<PurchaseQuotationItem> items = itemMapper.selectList(new LambdaQueryWrapper<PurchaseQuotationItem>()
                .eq(PurchaseQuotationItem::getMaterialId, materialId)
                .in(PurchaseQuotationItem::getQuotationId, headById.keySet()));
        if (items.isEmpty()) {
            return List.of();
        }

        // 供应商名称一次批量取，不做 N+1
        Set<Long> supplierIds = new HashSet<>();
        for (PurchaseQuotation h : heads) {
            supplierIds.add(h.getSupplierId());
        }
        Map<Long, BaseSupplier> supplierById = new HashMap<>();
        for (BaseSupplier s : supplierMapper.selectBatchIds(supplierIds)) {
            supplierById.put(s.getId(), s);
        }

        List<QuotationCompareRow> rows = new ArrayList<>();
        for (PurchaseQuotationItem item : items) {
            PurchaseQuotation head = headById.get(item.getQuotationId());
            if (head == null) {
                continue;
            }
            QuotationCompareRow row = new QuotationCompareRow();
            row.setQuotationId(head.getId());
            row.setDocNo(head.getDocNo());
            row.setSupplierId(head.getSupplierId());
            BaseSupplier supplier = supplierById.get(head.getSupplierId());
            if (supplier != null) {
                row.setSupplierCode(supplier.getCode());
                row.setSupplierName(supplier.getName());
            }
            row.setQuotationDate(head.getQuotationDate());
            row.setValidUntil(head.getValidUntil());
            row.setExpired(head.getValidUntil() != null && head.getValidUntil().isBefore(LocalDate.now()));
            row.setQuantity(item.getQuantity());
            row.setPrice(item.getPrice());
            row.setDiscountRate(item.getDiscountRate());
            row.setUnitPrice(item.getUnitPrice());
            row.setDeliveryDate(item.getDeliveryDate());
            row.setStatus(head.getStatus());
            row.setRemark(item.getRemark());
            rows.add(row);
        }
        // 折后单价升序；无交期排最后（采购员关心「能不能赶上需求日」）
        rows.sort((a, b) -> {
            BigDecimal pa = a.getUnitPrice() == null ? BigDecimal.ZERO : a.getUnitPrice();
            BigDecimal pb = b.getUnitPrice() == null ? BigDecimal.ZERO : b.getUnitPrice();
            int cmp = pa.compareTo(pb);
            if (cmp != 0) {
                return cmp;
            }
            LocalDate da = a.getDeliveryDate();
            LocalDate db = b.getDeliveryDate();
            if (da == null && db == null) {
                return 0;
            }
            if (da == null) {
                return 1;
            }
            if (db == null) {
                return -1;
            }
            return da.compareTo(db);
        });
        return rows.size() > size ? new ArrayList<>(rows.subList(0, size)) : rows;
    }

    // ---------------- 写入 ----------------

    @Transactional
    public PurchaseQuotation create(PurchaseQuotationRequest req) {
        validateRequest(req);
        PurchaseQuotation quotation = new PurchaseQuotation();
        quotation.setSupplierId(req.getSupplierId());
        quotation.setQuotationDate(req.getQuotationDate() != null ? req.getQuotationDate() : LocalDate.now());
        quotation.setValidUntil(req.getValidUntil());
        quotation.setPaymentDays(req.getPaymentDays());
        quotation.setSourceRequisitionId(req.getSourceRequisitionId());
        quotation.setSourceRequisitionNo(req.getSourceRequisitionNo());
        quotation.setRemark(req.getRemark());
        quotation.setStatus(STATUS_DRAFT);
        quotation.setDocNo(generateDocNo());
        quotationMapper.insert(quotation);

        BigDecimal total = saveItems(quotation.getId(), req.getItems());
        quotation.setTotalAmount(total);
        quotationMapper.updateById(quotation);
        fillExpired(List.of(quotation));
        return quotation;
    }

    /**
     * 改单：只放开草稿与被驳回（驳回单改完自动回草稿）。
     *
     * <p><b>两个可空字段必须显式 set</b>（坑 16）：{@code updateById} 跳过 null 字段，
     * 而 {@code validUntil} 与 {@code paymentDays} 都允许为空——漏了这一步就把
     * 「有效期从有改成空」变成静默不生效（M48 踩过，见设计 §5-⑪）。</p>
     */
    @Transactional
    public PurchaseQuotationResponse update(Long id, PurchaseQuotationRequest req) {
        validateRequest(req);
        PurchaseQuotation quotation = requireQuotation(id);
        if (!STATUS_DRAFT.equals(quotation.getStatus()) && !STATUS_REJECTED.equals(quotation.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有草稿/被驳回状态的报价才能修改");
        }
        quotation.setSupplierId(req.getSupplierId());
        quotation.setQuotationDate(req.getQuotationDate() != null ? req.getQuotationDate() : quotation.getQuotationDate());
        quotation.setValidUntil(req.getValidUntil());
        quotation.setPaymentDays(req.getPaymentDays());
        quotation.setSourceRequisitionId(req.getSourceRequisitionId());
        quotation.setSourceRequisitionNo(req.getSourceRequisitionNo());
        quotation.setRemark(req.getRemark());
        if (STATUS_REJECTED.equals(quotation.getStatus())) {
            quotation.setStatus(STATUS_DRAFT);
        }
        quotationMapper.updateById(quotation);

        itemMapper.delete(new LambdaQueryWrapper<PurchaseQuotationItem>()
                .eq(PurchaseQuotationItem::getQuotationId, id));
        BigDecimal total = saveItems(id, req.getItems());
        quotation.setTotalAmount(total);
        quotationMapper.updateById(quotation);

        // 可空字段显式 set：清空语义靠这里落地（坑 16 / 设计 §5-⑪）。
        // validUntil「有日期→长期有效」、paymentDays「有值→用供应商账期」、
        // 来源请购「选了→清掉」、remark「有值→空」四种清空都必须走 wrapper，
        // updateById 一律跳 null，静默不生效。
        LocalDateTime now = LocalDateTime.now();
        quotationMapper.update(null, new LambdaUpdateWrapper<PurchaseQuotation>()
                .eq(PurchaseQuotation::getId, id)
                .set(PurchaseQuotation::getValidUntil, req.getValidUntil())
                .set(PurchaseQuotation::getPaymentDays, req.getPaymentDays())
                .set(PurchaseQuotation::getSourceRequisitionId, req.getSourceRequisitionId())
                .set(PurchaseQuotation::getSourceRequisitionNo, req.getSourceRequisitionNo())
                .set(PurchaseQuotation::getRemark, req.getRemark())
                .set(PurchaseQuotation::getUpdatedTime, now)
                .set(PurchaseQuotation::getUpdatedBy, currentUserId()));
        return detail(id);
    }

    @Transactional
    public void delete(Long id) {
        PurchaseQuotation quotation = requireQuotation(id);
        if (!STATUS_DRAFT.equals(quotation.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有草稿状态的报价才能删除");
        }
        itemMapper.delete(new LambdaQueryWrapper<PurchaseQuotationItem>()
                .eq(PurchaseQuotationItem::getQuotationId, id));
        quotationMapper.deleteById(id);
    }

    /**
     * 提交：先校验有效期（过期报价批了也转不了单，不如现在就让采购改），
     * 再落 SUBMITTED 并按规则起流程；无匹配规则则停在 SUBMITTED 等人工审核。
     */
    @Transactional
    public void submit(Long id) {
        PurchaseQuotation quotation = requireQuotation(id);
        assertNotExpired(quotation);
        transition(quotation, STATUS_DRAFT, STATUS_REJECTED, STATUS_SUBMITTED);
        approvalEngine.start(BIZ, id, quotation.getDocNo(), quotation.getTotalAmount(),
                ApprovalBizType.SOURCE_MANUAL);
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

    @Transactional
    public void reject(Long id, String comment) {
        if (approvalEngine.findRunning(BIZ, id) != null) {
            approvalEngine.reject(BIZ, id, comment);
        } else {
            markRejected(id, comment);
        }
    }

    /** 审批链走完后的真实落地（回调入口） */
    @Transactional
    public void markApproved(Long id) {
        PurchaseQuotation quotation = requireQuotation(id);
        transition(quotation, STATUS_SUBMITTED, STATUS_APPROVED);
        quotation.setAuditorId(currentUserId());
        quotation.setAuditTime(LocalDateTime.now());
        quotationMapper.updateById(quotation);
    }

    @Transactional
    public void markRejected(Long id, String comment) {
        PurchaseQuotation quotation = requireQuotation(id);
        transition(quotation, STATUS_SUBMITTED, STATUS_REJECTED);
        quotation.setAuditorId(currentUserId());
        quotation.setAuditTime(LocalDateTime.now());
        quotationMapper.updateById(quotation);
    }

    /** 驳回回草稿：仅 REJECTED 可回退，清空审核痕迹，便于改价后重新报价 */
    @Transactional
    public void reopen(Long id) {
        PurchaseQuotation quotation = requireQuotation(id);
        transition(quotation, STATUS_REJECTED, STATUS_DRAFT);
        quotationMapper.update(null, new LambdaUpdateWrapper<PurchaseQuotation>()
                .eq(PurchaseQuotation::getId, id)
                .set(PurchaseQuotation::getAuditorId, null)
                .set(PurchaseQuotation::getAuditTime, null));
    }

    @Transactional
    public void close(Long id) {
        PurchaseQuotation quotation = requireQuotation(id);
        if (STATUS_CONVERTED.equals(quotation.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "报价已转为采购订单 " + quotation.getConvertedOrderNo() + "，不能关闭");
        }
        if (STATUS_CLOSED.equals(quotation.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "报价已关闭，请勿重复操作");
        }
        transition(quotation, STATUS_SUBMITTED, STATUS_APPROVED, STATUS_CLOSED);
        // 在途流程必须一起撤掉，否则待办里还挂着这张已作废的报价
        approvalEngine.cancel(BIZ, id, "报价作废");
    }

    /**
     * 转采购订单：只允许「已批准 + 未过期」，生成**草稿**订单（走订单自己的审批链）。
     *
     * <p>明细一律继承（物料、数量、折后单价、交期），只允许覆盖订单日期与备注。
     * 行交期为空时**不伪造**，交给 PO 的 {@code resolveDeliveryDate} 按物料提前期推算。
     * 状态回写用「条件更新 + 检查行数」做 CAS（坑 52）。</p>
     */
    @Transactional
    public QuotationConvertResponse convert(Long id, QuotationConvertRequest req) {
        PurchaseQuotation quotation = requireQuotation(id);
        if (!STATUS_APPROVED.equals(quotation.getStatus())) {
            if (STATUS_CONVERTED.equals(quotation.getStatus())) {
                throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                        "报价已转为采购订单 " + quotation.getConvertedOrderNo() + "，不能重复转单");
            }
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "只有已批准的报价才能转单，当前状态为 " + quotation.getStatus());
        }
        assertNotExpired(quotation);

        List<PurchaseQuotationItem> items = listItems(id);
        if (items.isEmpty()) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "报价没有明细，无法转单");
        }

        PurchaseOrderRequest orderReq = new PurchaseOrderRequest();
        orderReq.setSupplierId(quotation.getSupplierId());
        orderReq.setOrderDate(req != null && req.getOrderDate() != null ? req.getOrderDate() : LocalDate.now());
        orderReq.setPaymentDays(quotation.getPaymentDays());
        orderReq.setRemark(StringUtils.hasText(req == null ? null : req.getRemark())
                ? req.getRemark() : "源自采购报价单 " + quotation.getDocNo());
        List<PurchaseOrderRequest.Item> orderItems = new ArrayList<>();
        for (PurchaseQuotationItem qItem : items) {
            PurchaseOrderRequest.Item item = new PurchaseOrderRequest.Item();
            item.setMaterialId(qItem.getMaterialId());
            item.setQuantity(qItem.getQuantity());
            // 折后单价原样带入：订单没有折扣字段，靠报价单回溯原价与折扣率
            item.setPrice(qItem.getUnitPrice());
            // 交期为空照传 null，由 PO 按 orderDate + leadTimeDays 推算（不在这里造日期）
            item.setDeliveryDate(qItem.getDeliveryDate());
            item.setRemark(qItem.getRemark());
            orderItems.add(item);
        }
        orderReq.setItems(orderItems);

        PurchaseOrder order = orderService.create(orderReq);
        orderService.assignSourceQuotation(order.getId(), quotation.getId(), quotation.getDocNo());

        LocalDateTime now = LocalDateTime.now();
        int rows = quotationMapper.update(null, new LambdaUpdateWrapper<PurchaseQuotation>()
                .eq(PurchaseQuotation::getId, id)
                .eq(PurchaseQuotation::getStatus, STATUS_APPROVED)
                .set(PurchaseQuotation::getStatus, STATUS_CONVERTED)
                .set(PurchaseQuotation::getConvertedOrderId, order.getId())
                .set(PurchaseQuotation::getConvertedOrderNo, order.getDocNo())
                .set(PurchaseQuotation::getConvertedTime, now)
                // update(entity, wrapper) 不触发 MetaObjectHandler，必须显式填（坑 37）
                .set(PurchaseQuotation::getUpdatedTime, now)
                .set(PurchaseQuotation::getUpdatedBy, currentUserId()));
        if (rows == 0) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "该报价已被他人转单，请刷新后重试");
        }

        QuotationConvertResponse resp = new QuotationConvertResponse();
        resp.setOrderId(order.getId());
        resp.setOrderNo(order.getDocNo());
        return resp;
    }

    // ---------------- 私有方法 ----------------

    /** 有效期已过（NULL = 长期有效，永不判过期） */
    private void assertNotExpired(PurchaseQuotation quotation) {
        if (quotation.getValidUntil() != null && quotation.getValidUntil().isBefore(LocalDate.now())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "报价已于 " + quotation.getValidUntil() + " 过期，请修改有效期或重新报价");
        }
    }

    /** 过期标记只做展示：状态已结（转单/关闭）的单不标红 */
    private void fillExpired(List<PurchaseQuotation> list) {
        if (list == null || list.isEmpty()) {
            return;
        }
        LocalDate today = LocalDate.now();
        for (PurchaseQuotation q : list) {
            boolean closed = STATUS_CONVERTED.equals(q.getStatus()) || STATUS_CLOSED.equals(q.getStatus());
            boolean expired = !closed && q.getValidUntil() != null && q.getValidUntil().isBefore(today);
            q.setExpired(expired);
            q.setExpiredDays(expired ? (int) ChronoUnit.DAYS.between(q.getValidUntil(), today) : 0);
        }
    }

    /** 列表补供应商名称（一次 selectBatchIds，不做 N+1） */
    private void fillSupplierNames(List<PurchaseQuotation> list) {
        if (list == null || list.isEmpty()) {
            return;
        }
        Set<Long> ids = new HashSet<>();
        for (PurchaseQuotation q : list) {
            ids.add(q.getSupplierId());
        }
        Map<Long, BaseSupplier> byId = new HashMap<>();
        for (BaseSupplier s : supplierMapper.selectBatchIds(ids)) {
            byId.put(s.getId(), s);
        }
        for (PurchaseQuotation q : list) {
            BaseSupplier supplier = byId.get(q.getSupplierId());
            q.setSupplierName(supplier == null ? null : supplier.getName());
        }
    }

    private void transition(PurchaseQuotation quotation, String expected, String target) {
        if (!Objects.equals(expected, quotation.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "单据状态为 " + quotation.getStatus() + "，不允许流转到 " + target);
        }
        quotation.setStatus(target);
        quotationMapper.updateById(quotation);
    }

    private void transition(PurchaseQuotation quotation, String expectedA, String expectedB, String target) {
        if (!Objects.equals(expectedA, quotation.getStatus()) && !Objects.equals(expectedB, quotation.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "单据状态为 " + quotation.getStatus() + "，不允许流转到 " + target);
        }
        quotation.setStatus(target);
        quotationMapper.updateById(quotation);
    }

    private void transition(PurchaseQuotation quotation, String expectedA, String expectedB, String expectedC,
                            String target) {
        String s = quotation.getStatus();
        if (!Objects.equals(expectedA, s) && !Objects.equals(expectedB, s) && !Objects.equals(expectedC, s)) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "单据状态为 " + s + "，不允许流转到 " + target);
        }
        quotation.setStatus(target);
        quotationMapper.updateById(quotation);
    }

    private PurchaseQuotation requireQuotation(Long id) {
        PurchaseQuotation quotation = quotationMapper.selectById(id);
        if (quotation == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "采购报价单不存在");
        }
        return quotation;
    }

    private List<PurchaseQuotationItem> listItems(Long quotationId) {
        return itemMapper.selectList(new LambdaQueryWrapper<PurchaseQuotationItem>()
                .eq(PurchaseQuotationItem::getQuotationId, quotationId)
                .orderByAsc(PurchaseQuotationItem::getId));
    }

    /**
     * 保存明细并返回合计。折扣在这里就折成单价——落库后金额不再重算（金额必须物化）。
     *
     * <p><b>行交期不兜底</b>：留空就存 null，转单时由 PO 按「订单日期 + 物料提前期」推算。
     * 这与 M48 销售侧「留空取报价日期」不同——采购侧交期的语义是「货什么时候到」（设计 §5-④）。</p>
     */
    private BigDecimal saveItems(Long quotationId, List<PurchaseQuotationRequest.Item> items) {
        BigDecimal total = BigDecimal.ZERO;
        for (PurchaseQuotationRequest.Item req : items) {
            BigDecimal rate = req.getDiscountRate() == null ? BigDecimal.ZERO : req.getDiscountRate();
            BigDecimal price = req.getPrice() == null ? BigDecimal.ZERO : req.getPrice();
            BigDecimal unitPrice = price.multiply(HUNDRED.subtract(rate))
                    .divide(HUNDRED, 4, RoundingMode.HALF_UP);
            BigDecimal amount = unitPrice.multiply(req.getQuantity()).setScale(4, RoundingMode.HALF_UP);

            PurchaseQuotationItem item = new PurchaseQuotationItem();
            item.setQuotationId(quotationId);
            item.setMaterialId(req.getMaterialId());
            item.setQuantity(req.getQuantity());
            item.setPrice(price);
            item.setDiscountRate(rate);
            item.setUnitPrice(unitPrice);
            item.setAmount(amount);
            item.setDeliveryDate(req.getDeliveryDate());
            item.setRemark(req.getRemark());
            itemMapper.insert(item);
            total = total.add(amount);
        }
        return total;
    }

    /** 单据号：PQ + yyyyMMdd + 3 位流水（索引带 WHERE deleted = FALSE，普通 max 查询安全） */
    private String generateDocNo() {
        String prefix = "PQ" + LocalDate.now().format(DOC_DATE_FMT) + "-";
        PurchaseQuotation max = quotationMapper.selectOne(new LambdaQueryWrapper<PurchaseQuotation>()
                .likeRight(PurchaseQuotation::getDocNo, prefix)
                .orderByDesc(PurchaseQuotation::getDocNo)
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

    private void validateRequest(PurchaseQuotationRequest req) {
        if (req.getSupplierId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "供应商不能为空");
        }
        // M138 准入：报价单同样是「向该供应商采购」的入口
        supplierService.requirePurchasable(req.getSupplierId());
        Integer days = req.getPaymentDays();
        if (days != null && (days < 0 || days > 365)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "账期天数必须在 0~365 之间");
        }
        LocalDate quotationDate = req.getQuotationDate() != null ? req.getQuotationDate() : LocalDate.now();
        if (req.getValidUntil() != null && req.getValidUntil().isBefore(quotationDate)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "有效期不能早于报价日期");
        }
        if (req.getItems() == null || req.getItems().isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "报价明细不能为空");
        }
        Set<String> seen = new HashSet<>();
        for (PurchaseQuotationRequest.Item item : req.getItems()) {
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
            BigDecimal rate = item.getDiscountRate();
            if (rate != null && (rate.compareTo(BigDecimal.ZERO) < 0 || rate.compareTo(HUNDRED) > 0)) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "折扣率必须在 0~100 之间");
            }
            // 物料 + 交期去重：与采购订单同口径（M24-F），同物料允许多交期（设计 §4.3）
            if (!seen.add(item.getMaterialId() + "@" + item.getDeliveryDate())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "同一物料同一交期不能重复出现多条明细");
            }
        }
    }

    private Long currentUserId() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof Long userId) {
            return userId;
        }
        return null;
    }
}
