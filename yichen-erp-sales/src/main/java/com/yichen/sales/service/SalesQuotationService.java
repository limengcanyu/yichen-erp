package com.yichen.sales.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.ApprovalBizType;
import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.sales.dto.PriceQuoteView;
import com.yichen.sales.dto.QuotationConvertRequest;
import com.yichen.sales.dto.QuotationConvertResponse;
import com.yichen.sales.dto.QuotationRequest;
import com.yichen.sales.dto.QuotationResponse;
import com.yichen.sales.dto.SalesOrderRequest;
import com.yichen.sales.entity.SalesOrder;
import com.yichen.sales.entity.SalesQuotation;
import com.yichen.sales.entity.SalesQuotationItem;
import com.yichen.sales.mapper.SalesQuotationItemMapper;
import com.yichen.sales.mapper.SalesQuotationMapper;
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
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 销售报价单（M48）。
 *
 * <p>报价不是合同——它不占信用额度、不进 MRP 待交行、不碰库存、不出应收与凭证。
 * 全生命周期只有两件事：单据状态流转 + 明细价格。客户确认后 {@code convert} 生成**草稿**销售订单
 * （走订单自己的提交/审批链，不绕过）。</p>
 *
 * <p>金额口径见设计 §5①：{@code unitPrice = price × (1 - discountRate/100)}（4 位 HALF_UP），
 * {@code amount = unitPrice × quantity}（4 位 HALF_UP）。转单把 {@code unitPrice} 原样写进
 * 订单行 {@code price}，因此「报价单金额 ≡ 转单后订单金额」恒等。</p>
 */
@Service
@RequiredArgsConstructor
public class SalesQuotationService {

    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final BigDecimal HUNDRED = new BigDecimal("100");
    private static final String BIZ = ApprovalBizType.SALES_QUOTATION;

    private static final String STATUS_DRAFT = "DRAFT";
    private static final String STATUS_SUBMITTED = "SUBMITTED";
    private static final String STATUS_APPROVED = "APPROVED";
    private static final String STATUS_REJECTED = "REJECTED";
    private static final String STATUS_CONVERTED = "CONVERTED";
    private static final String STATUS_CLOSED = "CLOSED";

    private final SalesQuotationMapper quotationMapper;
    private final SalesQuotationItemMapper itemMapper;
    private final SalesOrderService orderService;
    private final BaseCustomerMapper customerMapper;
    private final BaseMaterialMapper materialMapper;
    private final ApprovalEngine approvalEngine;
    /** M139 准入闸（停用 / 暂停发货） */
    private final com.yichen.base.service.CustomerService customerService;

    /** 取价器（M135）：协议 > 物料参考价 > 无；报价单取的是**折扣前基价** */
    private final PriceResolver priceResolver;

    public IPage<SalesQuotation> page(long pageNum, long pageSize, String keyword, String status,
                                      Boolean onlyOpen, Boolean onlyExpired, Long customerId) {
        LambdaQueryWrapper<SalesQuotation> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            wrapper.like(SalesQuotation::getDocNo, keyword);
        }
        if (StringUtils.hasText(status)) {
            wrapper.eq(SalesQuotation::getStatus, status);
        }
        if (customerId != null) {
            wrapper.eq(SalesQuotation::getCustomerId, customerId);
        }
        // 未结 = 还没转成订单也还没作废：销售日常追的就是这批
        if (Boolean.TRUE.equals(onlyOpen)) {
            wrapper.notIn(SalesQuotation::getStatus, List.of(STATUS_CONVERTED, STATUS_CLOSED));
        }
        // 已过期 = 有效期已过且状态未结（结案的单过期没有意义）
        if (Boolean.TRUE.equals(onlyExpired)) {
            wrapper.lt(SalesQuotation::getValidUntil, LocalDate.now())
                    .in(SalesQuotation::getStatus,
                            List.of(STATUS_DRAFT, STATUS_SUBMITTED, STATUS_APPROVED, STATUS_REJECTED));
        }
        wrapper.orderByDesc(SalesQuotation::getCreatedTime);
        IPage<SalesQuotation> page = quotationMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
        fillExpired(page.getRecords());
        return page;
    }

    public QuotationResponse detail(Long id) {
        SalesQuotation quotation = requireQuotation(id);
        fillExpired(List.of(quotation));
        return QuotationResponse.of(quotation, listItems(id));
    }

    @Transactional
    public SalesQuotation create(QuotationRequest req) {
        validateRequest(req);
        SalesQuotation quotation = new SalesQuotation();
        quotation.setCustomerId(req.getCustomerId());
        quotation.setQuotationDate(req.getQuotationDate() != null ? req.getQuotationDate() : LocalDate.now());
        quotation.setValidUntil(req.getValidUntil());
        quotation.setPaymentDays(req.getPaymentDays());
        quotation.setRemark(req.getRemark());
        quotation.setStatus(STATUS_DRAFT);
        quotation.setDocNo(generateDocNo());
        quotationMapper.insert(quotation);

        BigDecimal total = saveItems(quotation.getId(), req.getItems(), quotation.getQuotationDate(),
                quotation.getCustomerId());
        quotation.setTotalAmount(total);
        quotationMapper.updateById(quotation);
        return quotation;
    }

    @Transactional
    public QuotationResponse update(Long id, QuotationRequest req) {
        validateRequest(req);
        SalesQuotation quotation = requireQuotation(id);
        if (!STATUS_DRAFT.equals(quotation.getStatus()) && !STATUS_REJECTED.equals(quotation.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有草稿/被驳回状态的报价才能修改");
        }
        quotation.setCustomerId(req.getCustomerId());
        quotation.setQuotationDate(req.getQuotationDate() != null ? req.getQuotationDate() : quotation.getQuotationDate());
        quotation.setValidUntil(req.getValidUntil());
        quotation.setRemark(req.getRemark());
        if (STATUS_REJECTED.equals(quotation.getStatus())) {
            quotation.setStatus(STATUS_DRAFT);
        }
        quotationMapper.updateById(quotation);

        itemMapper.delete(new LambdaQueryWrapper<SalesQuotationItem>()
                .eq(SalesQuotationItem::getQuotationId, id));
        BigDecimal total = saveItems(id, req.getItems(), quotation.getQuotationDate(),
                quotation.getCustomerId());
        quotation.setTotalAmount(total);
        quotationMapper.updateById(quotation);
        // 可空字段显式 set：清空语义靠这里落地（坑 16）。
        // validUntil 从「有日期」改成「长期有效」、remark 从有值改成空，都靠 updateById 是改不动的，
        // 所以这两列必须在 wrapper 里再写一遍。
        quotationMapper.update(null, new LambdaUpdateWrapper<SalesQuotation>()
                .eq(SalesQuotation::getId, id)
                .set(SalesQuotation::getValidUntil, req.getValidUntil())
                .set(SalesQuotation::getPaymentDays, req.getPaymentDays())
                .set(SalesQuotation::getRemark, req.getRemark()));
        return detail(id);
    }

    @Transactional
    public void delete(Long id) {
        SalesQuotation quotation = requireQuotation(id);
        if (!STATUS_DRAFT.equals(quotation.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有草稿状态的报价才能删除");
        }
        itemMapper.delete(new LambdaQueryWrapper<SalesQuotationItem>()
                .eq(SalesQuotationItem::getQuotationId, id));
        quotationMapper.deleteById(id);
    }

    /**
     * 提交：先校验有效期（过期报价批了也转不了单，不如现在就让销售改），
     * 再落 SUBMITTED 并按规则起流程；无匹配规则则停在 SUBMITTED 等人工审核。
     */
    @Transactional
    public void submit(Long id) {
        SalesQuotation quotation = requireQuotation(id);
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
        SalesQuotation quotation = requireQuotation(id);
        transition(quotation, STATUS_SUBMITTED, STATUS_APPROVED);
        quotation.setAuditorId(currentUserId());
        quotation.setAuditTime(LocalDateTime.now());
        quotationMapper.updateById(quotation);
    }

    @Transactional
    public void markRejected(Long id, String comment) {
        SalesQuotation quotation = requireQuotation(id);
        transition(quotation, STATUS_SUBMITTED, STATUS_REJECTED);
        quotation.setAuditorId(currentUserId());
        quotation.setAuditTime(LocalDateTime.now());
        quotationMapper.updateById(quotation);
    }

    /** 驳回回草稿：仅 REJECTED 可回退，清空审核痕迹，便于改价后重新报价 */
    @Transactional
    public void reopen(Long id) {
        SalesQuotation quotation = requireQuotation(id);
        transition(quotation, STATUS_REJECTED, STATUS_DRAFT);
        quotationMapper.update(null, new LambdaUpdateWrapper<SalesQuotation>()
                .eq(SalesQuotation::getId, id)
                .set(SalesQuotation::getAuditorId, null)
                .set(SalesQuotation::getAuditTime, null));
    }

    @Transactional
    public void close(Long id) {
        SalesQuotation quotation = requireQuotation(id);
        if (STATUS_CONVERTED.equals(quotation.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "报价已转为销售订单 " + quotation.getConvertedOrderNo() + "，不能关闭");
        }
        if (STATUS_CLOSED.equals(quotation.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "报价已关闭，请勿重复操作");
        }
        transition(quotation, STATUS_DRAFT, STATUS_SUBMITTED, STATUS_APPROVED, STATUS_REJECTED, STATUS_CLOSED);
        // 在途流程必须一起撤掉，否则待办里还挂着这张已作废的报价
        approvalEngine.cancel(BIZ, id, "报价作废");
    }

    /**
     * 转销售订单：只允许「已批准 + 未过期」，生成**草稿**订单（走订单自己的审批链）。
     *
     * <p>明细一律继承（物料、数量、折后单价、交期），只允许覆盖订单日期与备注。
     * 状态回写用「条件更新 + 检查行数」做 CAS（坑 52）：并发下两个请求只有一个能把
     * {@code APPROVED} 改成 {@code CONVERTED}，另一个收到 0 行必须报错并回滚刚建的订单。</p>
     */
    @Transactional
    public QuotationConvertResponse convert(Long id, QuotationConvertRequest req) {
        SalesQuotation quotation = requireQuotation(id);
        if (!STATUS_APPROVED.equals(quotation.getStatus())) {
            if (STATUS_CONVERTED.equals(quotation.getStatus())) {
                throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                        "报价已转为销售订单 " + quotation.getConvertedOrderNo() + "，不能重复转单");
            }
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "只有已批准的报价才能转单，当前状态为 " + quotation.getStatus());
        }
        assertNotExpired(quotation);

        List<SalesQuotationItem> items = listItems(id);
        if (items.isEmpty()) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "报价没有明细，无法转单");
        }

        SalesOrderRequest orderReq = new SalesOrderRequest();
        orderReq.setCustomerId(quotation.getCustomerId());
        orderReq.setOrderDate(req != null && req.getOrderDate() != null ? req.getOrderDate() : LocalDate.now());
        orderReq.setPaymentDays(quotation.getPaymentDays());
        orderReq.setRemark(StringUtils.hasText(req == null ? null : req.getRemark())
                ? req.getRemark() : "源自报价单 " + quotation.getDocNo());
        List<SalesOrderRequest.Item> orderItems = new ArrayList<>();
        for (SalesQuotationItem qItem : items) {
            SalesOrderRequest.Item item = new SalesOrderRequest.Item();
            item.setMaterialId(qItem.getMaterialId());
            item.setQuantity(qItem.getQuantity());
            // 折后单价原样带入：订单不再有折扣字段，靠报价单回溯原价与折扣率
            item.setPrice(qItem.getUnitPrice());
            item.setDeliveryDate(qItem.getDeliveryDate());
            item.setRemark(qItem.getRemark());
            orderItems.add(item);
        }
        orderReq.setItems(orderItems);

        SalesOrder order = orderService.create(orderReq);
        orderService.assignSourceQuotation(order.getId(), quotation.getId(), quotation.getDocNo());

        LocalDateTime now = LocalDateTime.now();
        int rows = quotationMapper.update(null, new LambdaUpdateWrapper<SalesQuotation>()
                .eq(SalesQuotation::getId, id)
                .eq(SalesQuotation::getStatus, STATUS_APPROVED)
                .set(SalesQuotation::getStatus, STATUS_CONVERTED)
                .set(SalesQuotation::getConvertedOrderId, order.getId())
                .set(SalesQuotation::getConvertedOrderNo, order.getDocNo())
                .set(SalesQuotation::getConvertedTime, now)
                // update(entity, wrapper) 不触发 MetaObjectHandler，必须显式填（坑 37）
                .set(SalesQuotation::getUpdatedTime, now)
                .set(SalesQuotation::getUpdatedBy, currentUserId()));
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
    private void assertNotExpired(SalesQuotation quotation) {
        if (quotation.getValidUntil() != null && quotation.getValidUntil().isBefore(LocalDate.now())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "报价已于 " + quotation.getValidUntil() + " 过期，请修改有效期或重新报价");
        }
    }

    /** 过期标记只做展示：状态已结（转单/关闭）的单不标红 */
    private void fillExpired(List<SalesQuotation> list) {
        if (list == null || list.isEmpty()) {
            return;
        }
        LocalDate today = LocalDate.now();
        for (SalesQuotation q : list) {
            boolean closed = STATUS_CONVERTED.equals(q.getStatus()) || STATUS_CLOSED.equals(q.getStatus());
            boolean expired = !closed && q.getValidUntil() != null && q.getValidUntil().isBefore(today);
            q.setExpired(expired);
            q.setExpiredDays(expired ? (int) ChronoUnit.DAYS.between(q.getValidUntil(), today) : 0);
        }
    }

    private void transition(SalesQuotation quotation, String expected, String target) {
        if (!Objects.equals(expected, quotation.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "单据状态为 " + quotation.getStatus() + "，不允许流转到 " + target);
        }
        quotation.setStatus(target);
        quotationMapper.updateById(quotation);
    }

    private void transition(SalesQuotation quotation, String expectedA, String expectedB, String target) {
        if (!Objects.equals(expectedA, quotation.getStatus()) && !Objects.equals(expectedB, quotation.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "单据状态为 " + quotation.getStatus() + "，不允许流转到 " + target);
        }
        quotation.setStatus(target);
        quotationMapper.updateById(quotation);
    }

    /** 五态守卫：作废允许 DRAFT/SUBMITTED/APPROVED/REJECTED（CONVERTED 与 CLOSED 已在调用前拦掉） */
    private void transition(SalesQuotation quotation, String a, String b, String c, String d, String target) {
        String s = quotation.getStatus();
        if (!Objects.equals(a, s) && !Objects.equals(b, s) && !Objects.equals(c, s) && !Objects.equals(d, s)) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "单据状态为 " + s + "，不允许流转到 " + target);
        }
        quotation.setStatus(target);
        quotationMapper.updateById(quotation);
    }

    private SalesQuotation requireQuotation(Long id) {
        SalesQuotation quotation = quotationMapper.selectById(id);
        if (quotation == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "销售报价单不存在");
        }
        return quotation;
    }

    private List<SalesQuotationItem> listItems(Long quotationId) {
        return itemMapper.selectList(new LambdaQueryWrapper<SalesQuotationItem>()
                .eq(SalesQuotationItem::getQuotationId, quotationId)
                .orderByAsc(SalesQuotationItem::getId));
    }

    /**
     * 保存明细并返回合计。折扣在这里就折成单价——落库后金额不再重算（金额必须物化，设计 Q11）。
     *
     * @param quotationDate 报价日期，行交期留空时兜底为它（与订单「行交期空取订单日期」同口径）
     * @param customerId    客户 id（M135 取价用；为空则只能回落物料参考价）
     */
    private BigDecimal saveItems(Long quotationId, List<QuotationRequest.Item> items, LocalDate quotationDate,
                                Long customerId) {
        BigDecimal total = BigDecimal.ZERO;
        for (QuotationRequest.Item req : items) {
            BigDecimal rate = req.getDiscountRate() == null ? BigDecimal.ZERO : req.getDiscountRate();
            // M135 取价：请求没给价才走协议/参考价（这里取的是**折扣前基价**，设计 D8）
            PriceQuoteView quote = priceResolver.resolve(customerId, req.getMaterialId(),
                    req.getQuantity(), quotationDate);
            boolean manual = req.getPrice() != null;
            BigDecimal price = manual ? req.getPrice() : quote.getPrice();
            // unitPrice = price × (100 - rate) / 100，4 位 HALF_UP
            BigDecimal unitPrice = price.multiply(HUNDRED.subtract(rate))
                    .divide(HUNDRED, 4, RoundingMode.HALF_UP);
            BigDecimal amount = unitPrice.multiply(req.getQuantity()).setScale(4, RoundingMode.HALF_UP);

            SalesQuotationItem item = new SalesQuotationItem();
            item.setQuotationId(quotationId);
            item.setMaterialId(req.getMaterialId());
            item.setQuantity(req.getQuantity());
            item.setPrice(price);
            item.setPriceSource(manual ? PriceQuoteView.MANUAL : quote.getSource());
            item.setAgreementId(PriceQuoteView.AGREEMENT.equals(quote.getSource())
                    ? quote.getAgreementId() : null);
            item.setAgreementPrice(quote.getAgreementPrice());
            item.setDiscountRate(rate);
            item.setUnitPrice(unitPrice);
            item.setAmount(amount);
            item.setDeliveryDate(req.getDeliveryDate() != null ? req.getDeliveryDate()
                    : (quotationDate != null ? quotationDate : LocalDate.now()));
            item.setRemark(req.getRemark());
            itemMapper.insert(item);
            total = total.add(amount);
        }
        return total;
    }

    /** 单据号：SQ + yyyyMMdd + 3 位流水（索引带 WHERE deleted = FALSE，普通 max 查询安全） */
    private String generateDocNo() {
        String prefix = "SQ" + LocalDate.now().format(DOC_DATE_FMT) + "-";
        SalesQuotation max = quotationMapper.selectOne(new LambdaQueryWrapper<SalesQuotation>()
                .likeRight(SalesQuotation::getDocNo, prefix)
                .orderByDesc(SalesQuotation::getDocNo)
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

    private void validateRequest(QuotationRequest req) {
        if (req.getCustomerId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "客户不能为空");
        }
        // M139 准入闸：停用 30009 / 暂停发货 30010
        customerService.requireShippable(req.getCustomerId());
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
        Set<Long> seen = new HashSet<>();
        for (QuotationRequest.Item item : req.getItems()) {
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
            // 单价可空（M135）：空 = 基价由 PriceResolver 取（协议 > 物料参考价 > 无）；
            // 与订单同口径，只有「显式填了负数」才是参数错误
            if (item.getPrice() != null && item.getPrice().compareTo(BigDecimal.ZERO) < 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "明细单价不能为负数");
            }
            BigDecimal rate = item.getDiscountRate();
            if (rate != null && (rate.compareTo(BigDecimal.ZERO) < 0 || rate.compareTo(HUNDRED) > 0)) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "折扣率必须在 0~100 之间");
            }
            // 物料级去重：与销售订单同口径，否则转单时订单校验会拒（设计 §4.2）
            if (!seen.add(item.getMaterialId())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "同一物料不能重复出现多条明细");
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
