package com.yichen.sales.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.common.spi.UserDisplayPort;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.ApprovalBizType;
import com.yichen.workflow.service.ApprovalEngine;
import com.yichen.sales.dto.PriceQuoteView;
import com.yichen.sales.dto.SalesOrderRequest;
import com.yichen.sales.dto.SalesOrderResponse;
import com.yichen.sales.entity.SalesOrder;
import com.yichen.sales.entity.SalesOrderItem;
import com.yichen.sales.mapper.SalesOrderItemMapper;
import com.yichen.sales.mapper.SalesOrderMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 销售订单服务：单据号生成、明细校验、状态机流转
 */
@Service
@RequiredArgsConstructor
public class SalesOrderService {

    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final SalesOrderMapper orderMapper;
    private final SalesOrderItemMapper itemMapper;
    private final BaseMaterialMapper materialMapper;
    private final BaseCustomerMapper customerMapper;
    private final com.yichen.sales.mapper.SalesDeliveryMapper deliveryMapper;
    private final SalesPromiseReportService promiseReportService;
    private final ApprovalEngine approvalEngine;
    private final SalesCreditService creditService;
    /** M139 准入闸（停用 / 暂停发货）；base 模块的服务，sales 单向依赖 base */
    private final com.yichen.base.service.CustomerService customerService;

    /** 取价器（M135）：协议 > 物料参考价 > 无 */
    private final PriceResolver priceResolver;

    /** 用户档案（M84 回填签单人姓名 + 校验签单人存在）。多实现保护见坑 53。 */
    private final ObjectProvider<UserDisplayPort> userPortProvider;

    private static final String BIZ = ApprovalBizType.SALES_ORDER;

    public IPage<SalesOrder> page(long pageNum, long pageSize, String keyword, String status) {
        return page(pageNum, pageSize, keyword, status, null);
    }

    /**
     * 列表分页（M29 加承诺状态筛选）。
     *
     * <p>{@code promiseStatus} 有值时先算出满足条件的订单 id 再 {@code IN}：列表分页在库上做，
     * 不能先拉全量订单在内存里筛。**id 集合为空必须直接返回空页**——退化成不筛会让用户
     * 以为筛了其实看到的是全量，比筛不出来更糟。
     */
    public IPage<SalesOrder> page(long pageNum, long pageSize, String keyword, String status,
                                  String promiseStatus) {
        LambdaQueryWrapper<SalesOrder> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            wrapper.like(SalesOrder::getDocNo, keyword);
        }
        if (StringUtils.hasText(status)) {
            wrapper.eq(SalesOrder::getStatus, status);
        }
        if (StringUtils.hasText(promiseStatus)) {
            Set<Long> ids = promiseReportService.orderIdsByPromiseStatus(promiseStatus, null);
            if (ids.isEmpty()) {
                return new Page<>(pageNum, pageSize, 0);
            }
            wrapper.in(SalesOrder::getId, ids);
        }
        wrapper.orderByDesc(SalesOrder::getCreatedTime);
        IPage<SalesOrder> page = orderMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
        fillPromises(page.getRecords());
        fillSalesmanNames(page.getRecords());
        return page;
    }

    /**
     * 回填承诺日展示字段（M28/M29）：一次 in 查询算完，避免每行再查明细。
     *
     * <p>M28 口径：{@code latestPromiseDate} 取明细已承诺行里最晚的一天（全未承诺则为 null），
     * {@code promiseLateCount} 数「承诺日晚于客户要求日」的行数——要求日为空按订单日期比，
     * 与 open-items 的兜底一致。
     *
     * <p>M29 追加：{@code promiseOverdueCount} / {@code promiseOverdueDays} 是「<b>未交完</b>且承诺日已过」
     * 的行数与最大逾期天数。已交完的行不算逾期——它归达成率，两处语义不能混。
     * 只做展示，不改任何落库字段。
     */
    private void fillPromises(List<SalesOrder> orders) {
        if (orders == null || orders.isEmpty()) {
            return;
        }
        List<Long> orderIds = orders.stream().map(SalesOrder::getId).toList();
        List<SalesOrderItem> items = itemMapper.selectList(new LambdaQueryWrapper<SalesOrderItem>()
                .in(SalesOrderItem::getOrderId, orderIds));
        Map<Long, LocalDate> latest = new HashMap<>();
        Map<Long, Integer> lateCount = new HashMap<>();
        Map<Long, Integer> overdueCount = new HashMap<>();
        Map<Long, Integer> overdueDays = new HashMap<>();
        Map<Long, LocalDate> orderDate = new HashMap<>();
        LocalDate today = LocalDate.now();
        for (SalesOrder o : orders) {
            orderDate.put(o.getId(), o.getOrderDate());
        }
        for (SalesOrderItem it : items) {
            if (it.getPromisedDate() == null) {
                continue;
            }
            latest.merge(it.getOrderId(), it.getPromisedDate(),
                    (a, b) -> a.isAfter(b) ? a : b);
            LocalDate request = it.getDeliveryDate() != null ? it.getDeliveryDate() : orderDate.get(it.getOrderId());
            if (request != null && it.getPromisedDate().isAfter(request)) {
                lateCount.merge(it.getOrderId(), 1, Integer::sum);
            }
            // 未交完 + 承诺日已过 = 承诺逾期（该追的）
            BigDecimal delivered = it.getDeliveredQty() == null ? BigDecimal.ZERO : it.getDeliveredQty();
            BigDecimal quantity = it.getQuantity() == null ? BigDecimal.ZERO : it.getQuantity();
            if (delivered.compareTo(quantity) < 0 && it.getPromisedDate().isBefore(today)) {
                overdueCount.merge(it.getOrderId(), 1, Integer::sum);
                int days = (int) java.time.temporal.ChronoUnit.DAYS.between(it.getPromisedDate(), today);
                overdueDays.merge(it.getOrderId(), days, Math::max);
            }
        }
        for (SalesOrder o : orders) {
            o.setLatestPromiseDate(latest.get(o.getId()));
            o.setPromiseLateCount(lateCount.getOrDefault(o.getId(), 0));
            o.setPromiseOverdueCount(overdueCount.getOrDefault(o.getId(), 0));
            o.setPromiseOverdueDays(overdueDays.getOrDefault(o.getId(), 0));
        }
    }

    public SalesOrderResponse detail(Long id) {
        SalesOrder order = requireOrder(id);
        fillSalesmanNames(List.of(order));
        return SalesOrderResponse.of(order, listItems(id));
    }

    /**
     * 回填签单人姓名（M84，展示字段不落库）。
     * <p>列表与详情两个出口都要走——只回填一个会出现「列表有名字、抽屉里是 id」（坑 58）。
     */
    private void fillSalesmanNames(List<SalesOrder> orders) {
        if (orders == null || orders.isEmpty()) return;
        List<Long> ids = orders.stream().map(SalesOrder::getSalesmanId).filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) return;
        UserDisplayPort port = userPortProvider.orderedStream().findFirst().orElse(null);
        if (port == null) return;
        Map<Long, String> names = port.displayNames(ids);
        for (SalesOrder o : orders) {
            if (o.getSalesmanId() != null) {
                o.setSalesmanName(names.get(o.getSalesmanId()));
            }
        }
    }

    /**
     * 校验并解析签单人（M84）：显式传了就校验存在，没传就回退客户归属。
     * <p>取不到用户组件时<b>跳过校验</b>而不是抛错——归属是记账附加信息，不该让建单失败（坑 65）。
     */
    private Long resolveSalesmanId(Long requested, Long customerId) {
        UserDisplayPort port = userPortProvider.orderedStream().findFirst().orElse(null);
        if (requested != null) {
            if (port != null && port.load(List.of(requested)).isEmpty()) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "指定的业务员不存在");
            }
            return requested;
        }
        if (customerId == null) return null;
        BaseCustomer customer = customerMapper.selectById(customerId);
        return customer == null ? null : customer.getSalesmanId();
    }

    @Transactional
    public SalesOrder create(SalesOrderRequest req) {
        validateRequest(req);
        SalesOrder order = new SalesOrder();
        order.setCustomerId(req.getCustomerId());
        order.setOrderDate(req.getOrderDate() != null ? req.getOrderDate() : LocalDate.now());
        order.setPaymentDays(req.getPaymentDays());
        // 签单人：显式传了用传的，没传回退客户归属（M84 D3）
        order.setSalesmanId(resolveSalesmanId(req.getSalesmanId(), req.getCustomerId()));
        order.setRemark(req.getRemark());
        order.setStatus("DRAFT");
        // 价税模式（M146）：留空 = 含税，与全部历史单据一致
        order.setTaxMode(com.yichen.common.util.TaxMode.normalize(req.getTaxMode()));
        order.setDocNo(generateDocNo());
        orderMapper.insert(order);

        BigDecimal total = saveItems(order.getId(), req.getItems(), order.getTaxMode());
        order.setTotalAmount(total);
        // 头级交期只做冗余，真值在行；必须由 service 重算，禁止页面直接写头
        order.setDeliveryDate(earliestDelivery(order.getId()));
        orderMapper.updateById(order);
        return order;
    }

    @Transactional
    public SalesOrderResponse update(Long id, SalesOrderRequest req) {
        validateRequest(req);
        SalesOrder order = requireOrder(id);
        if (!"DRAFT".equals(order.getStatus()) && !"REJECTED".equals(order.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有草稿/被驳回状态的订单才能修改");
        }
        // 改签单人：已有未删出库就拒绝——出库那一刻应收已按原签单人定格，改订单会让两张表对不上（M84 D9）
        if (req.getSalesmanId() != null && !req.getSalesmanId().equals(order.getSalesmanId())) {
            assertNoDelivery(id);
            order.setSalesmanId(resolveSalesmanId(req.getSalesmanId(), req.getCustomerId()));
        }
        order.setCustomerId(req.getCustomerId());
        order.setOrderDate(req.getOrderDate() != null ? req.getOrderDate() : order.getOrderDate());
        order.setRemark(req.getRemark());
        // 价税模式（M146）：留空 = 保留原口径（不是改回含税），显式传才切换
        if (req.getTaxMode() != null) {
            order.setTaxMode(com.yichen.common.util.TaxMode.normalize(req.getTaxMode()));
        }
        if ("REJECTED".equals(order.getStatus())) {
            order.setStatus("DRAFT");
        }
        orderMapper.updateById(order);

        itemMapper.delete(new LambdaQueryWrapper<SalesOrderItem>().eq(SalesOrderItem::getOrderId, id));
        BigDecimal total = saveItems(id, req.getItems(), order.getTaxMode());
        order.setTotalAmount(total);
        order.setDeliveryDate(earliestDelivery(id));
        orderMapper.updateById(order);
        // paymentDays 允许为空（NULL = 用客户账期），updateById 跳 null，必须显式 set（同坑 16）
        orderMapper.update(null, new LambdaUpdateWrapper<SalesOrder>()
                .eq(SalesOrder::getId, id)
                .set(SalesOrder::getPaymentDays, req.getPaymentDays()));
        return detail(id);
    }

    @Transactional
    public void delete(Long id) {
        SalesOrder order = requireOrder(id);
        if (!"DRAFT".equals(order.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有草稿状态的订单才能删除");
        }
        itemMapper.delete(new LambdaQueryWrapper<SalesOrderItem>().eq(SalesOrderItem::getOrderId, id));
        orderMapper.deleteById(id);
    }

    /**
     * 提交：先做信用预检（M47，BLOCK/逾期直接拒，用户此刻就能改），再落 SUBMITTED 并按规则起流程；
     * 无匹配规则则停在 SUBMITTED 等人工审核（C1/C3）。
     */
    @Transactional
    public void submit(Long id) {
        SalesOrder order = requireOrder(id);
        // M103：本单来源订单有生效放行单时，额度闸放行（逾期仍拦）
        creditService.assertAllowed(order.getCustomerId(), amount(order), order.getId(), order.getId());
        transition(order, "DRAFT", "REJECTED", "SUBMITTED");
        approvalEngine.start(BIZ, id, order.getDocNo(), order.getTotalAmount(),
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

    /**
     * 审批链走完后的真实落地（改造前的 approve 方法体）。
     *
     * <p>M47：审批可能跨几天，期间额度会被别的单吃掉，所以落地前**再校验一次**（设计 R3）。
     * 校验放在 transition 之前——拒绝时状态必须仍是 SUBMITTED，审批人还能驳回。</p>
     */
    @Transactional
    public void markApproved(Long id) {
        SalesOrder order = requireOrder(id);
        creditService.assertAllowed(order.getCustomerId(), amount(order), order.getId(), order.getId());
        transition(order, "SUBMITTED", "APPROVED");
        order.setAuditorId(currentUserId());
        order.setAuditTime(LocalDateTime.now());
        orderMapper.updateById(order);
    }

    @Transactional
    public void markRejected(Long id, String comment) {
        SalesOrder order = requireOrder(id);
        transition(order, "SUBMITTED", "REJECTED");
        order.setAuditorId(currentUserId());
        order.setAuditTime(LocalDateTime.now());
        orderMapper.updateById(order);
    }

    /**
     * 有未删出库单时不允许改签单人（M84 D9）。
     *
     * <p>为什么不是「只拦已审核出库」：草稿出库单也说明有人已经按这个人开单了，
     * 允许此时改签单人，等那张草稿审核时就会取到<b>新的</b>签单人，
     * 而用户以为「这单是原来那个人签的」——责任就此错位，事后追不出来。
     */
    private void assertNoDelivery(Long orderId) {
        Long count = deliveryMapper.selectCount(new LambdaQueryWrapper<com.yichen.sales.entity.SalesDelivery>()
                .eq(com.yichen.sales.entity.SalesDelivery::getOrderId, orderId));
        if (count != null && count > 0) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "该订单已出库，应收已按原签单人记档，不能再改");
        }
    }

    /** 驳回回草稿：仅 REJECTED 可回退，清空审核痕迹，便于重新编辑或删除 */
    @Transactional
    public void reopenToDraft(Long id) {
        SalesOrder order = requireOrder(id);
        transition(order, "REJECTED", "DRAFT");
        // updateById 会忽略 null，需用 UpdateWrapper 显式清空审核痕迹
        orderMapper.update(null, new LambdaUpdateWrapper<SalesOrder>()
                .eq(SalesOrder::getId, id)
                .set(SalesOrder::getAuditorId, null)
                .set(SalesOrder::getAuditTime, null));
    }

    @Transactional
    public void close(Long id) {
        SalesOrder order = requireOrder(id);
        transition(order, "APPROVED", "SUBMITTED", "CLOSED");
        // 在途流程必须一起撤掉，否则待办里还挂着这张已作废的单（C14）
        approvalEngine.cancel(BIZ, id, "单据作废");
    }

    /**
     * 写入报价来源（M48 转单时调用）。
     *
     * <p>刻意不塞进 {@code create}：创建路径不该知道「报价」这个概念，
     * 否则所有手工建单都要多传两个永远为空的参数。</p>
     */
    @Transactional
    public void assignSourceQuotation(Long orderId, Long quotationId, String quotationNo) {
        orderMapper.update(null, new LambdaUpdateWrapper<SalesOrder>()
                .eq(SalesOrder::getId, orderId)
                .set(SalesOrder::getSourceQuotationId, quotationId)
                .set(SalesOrder::getSourceQuotationNo, quotationNo));
    }

    // ---------------- 私有方法 ----------------

    private void transition(SalesOrder order, String expected, String target) {
        if (!expected.equals(order.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "单据状态为 " + order.getStatus() + "，不允许流转到 " + target);
        }
        order.setStatus(target);
        orderMapper.updateById(order);
    }

    private void transition(SalesOrder order, String expectedA, String expectedB, String target) {
        if (!expectedA.equals(order.getStatus()) && !expectedB.equals(order.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "单据状态为 " + order.getStatus() + "，不允许流转到 " + target);
        }
        order.setStatus(target);
        orderMapper.updateById(order);
    }

    private SalesOrder requireOrder(Long id) {
        SalesOrder order = orderMapper.selectById(id);
        if (order == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "销售订单不存在");
        }
        return order;
    }

    private List<SalesOrderItem> listItems(Long orderId) {
        return itemMapper.selectList(new LambdaQueryWrapper<SalesOrderItem>()
                .eq(SalesOrderItem::getOrderId, orderId)
                .orderByAsc(SalesOrderItem::getId));
    }

    /** 明细最早交期：头级冗余的唯一来源 */
    private LocalDate earliestDelivery(Long orderId) {
        return listItems(orderId).stream()
                .map(SalesOrderItem::getDeliveryDate)
                .filter(Objects::nonNull)
                .min(LocalDate::compareTo)
                .orElse(null);
    }

    /** 账期天数 0..365；0 = 现结。null 合法（= 用客户账期） */
    private void validatePaymentDays(Integer days) {
        if (days != null && (days < 0 || days > 365)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "账期天数必须在 0~365 之间");
        }
    }

    private void validateRequest(SalesOrderRequest req) {
        // 价税模式只允许含税/不含税（M146，D10）：非法值报参数错误，不静默按含税处理
        try {
            com.yichen.common.util.TaxMode.normalize(req.getTaxMode());
        } catch (IllegalArgumentException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, e.getMessage());
        }
        if (req.getCustomerId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "客户不能为空");
        }
        // M139 准入闸：停用 30009 / 暂停发货 30010（查不到仍 10001，与坑 65 的「风控查不到就放行」不是一类）
        customerService.requireShippable(req.getCustomerId());
        validatePaymentDays(req.getPaymentDays());
        if (req.getItems() == null || req.getItems().isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "销售明细不能为空");
        }
        Set<Long> seen = new HashSet<>();
        for (SalesOrderRequest.Item item : req.getItems()) {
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
            // 单价可空（M135）：空 = 由 PriceResolver 取价（协议 > 物料参考价 > 无）。
            // 只有「显式填了负数」才是参数错误——不能让「没填」被当成 -0 拦下来
            if (item.getPrice() != null && item.getPrice().compareTo(BigDecimal.ZERO) < 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "明细单价不能为负数");
            }
            if (!seen.add(item.getMaterialId())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "同一物料不能重复出现多条明细");
            }
            // 税率（M145）：0~100%，允许 0（免税/零税率货物）；范围外的请求在入口就挡，
            // 不能让 TaxSplit 的 IllegalArgumentException 变成 500
            if (item.getTaxRate() != null
                    && (item.getTaxRate().signum() < 0 || item.getTaxRate().compareTo(BigDecimal.ONE) > 0)) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "明细税率必须在 0~1 之间（如 0.13 = 13%）");
            }
        }
    }

    /** 保存明细并计算总金额 */
    private BigDecimal saveItems(Long orderId, List<SalesOrderRequest.Item> items, String taxMode) {
        SalesOrder head = orderMapper.selectById(orderId);
        BigDecimal total = BigDecimal.ZERO;
        for (SalesOrderRequest.Item req : items) {
            SalesOrderItem item = new SalesOrderItem();
            item.setOrderId(orderId);
            item.setMaterialId(req.getMaterialId());
            item.setQuantity(req.getQuantity());
            // M135 取价：请求没给价才走协议/参考价；给了就按手工价，但协议价快照照留（设计 D6）
            PriceQuoteView quote = priceResolver.resolve(
                    head != null ? head.getCustomerId() : null,
                    req.getMaterialId(),
                    req.getQuantity(),
                    head != null ? head.getOrderDate() : null);
            boolean manual = req.getPrice() != null;
            BigDecimal rate = req.getTaxRate();
            if (rate == null) {
                BaseMaterial mat = materialMapper.selectById(req.getMaterialId());
                rate = mat == null ? BigDecimal.ZERO : com.yichen.common.util.TaxSplit.rateOf(mat.getTaxRate());
            }
            boolean exclusive = com.yichen.common.util.TaxMode.isExclusive(taxMode);
            BigDecimal grossPrice = manual ? req.getPrice() : quote.getPrice();
            // D8：价格表（客户协议 / 物料参考价 / 报价单）一律按含税维护，价外单据自动取价时倒算净单价；
            // 手工价是业务员自己敲的数、前端已按口径换算过，这里不再二次折算
            BigDecimal price = exclusive && !manual
                    ? com.yichen.common.util.TaxSplit.of(grossPrice, rate).net()
                    : grossPrice;
            item.setPrice(price);
            item.setPriceSource(manual ? PriceQuoteView.MANUAL : quote.getSource());
            item.setAgreementId(PriceQuoteView.AGREEMENT.equals(quote.getSource()) ? quote.getAgreementId() : null);
            item.setAgreementPrice(quote.getAgreementPrice());
            // 金额口径（M146）：价内时 qty × price 就是含税合计；价外时它是净额，合计要由 净额 + 税额 得出
            BigDecimal entryAmount = item.getQuantity().multiply(item.getPrice());
            com.yichen.common.util.TaxSplit.Split salesSplit = exclusive
                    ? com.yichen.common.util.TaxSplit.ofExclusive(entryAmount, rate)
                    : com.yichen.common.util.TaxSplit.of(entryAmount, rate);
            // amount 在任何口径下都是含税合计（D1），下游凭证/应收/报表因此一行都不用改
            item.setAmount(exclusive ? salesSplit.net().add(salesSplit.tax()) : entryAmount);
            item.setTaxRate(rate);
            item.setTaxMode(taxMode);
            item.setNetAmount(salesSplit.net());
            item.setTaxAmount(salesSplit.tax());
            item.setDeliveredQty(BigDecimal.ZERO);
            // 行交期留空 = 取订单日期：MRP 必须每行都有需求日，空值会让需求在某次查询里凭空消失
            item.setDeliveryDate(req.getDeliveryDate() != null ? req.getDeliveryDate()
                    : (head != null && head.getOrderDate() != null ? head.getOrderDate() : LocalDate.now()));
            item.setRemark(req.getRemark());
            item.setRowStatus("NORMAL");
            itemMapper.insert(item);
            total = total.add(item.getAmount());
        }
        return total;
    }

    /** 单据号：SO + yyyyMMdd + 3 位流水 */
    private String generateDocNo() {
        String prefix = "SO" + LocalDate.now().format(DOC_DATE_FMT) + "-";
        SalesOrder max = orderMapper.selectOne(new LambdaQueryWrapper<SalesOrder>()
                .likeRight(SalesOrder::getDocNo, prefix)
                .orderByDesc(SalesOrder::getDocNo)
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

    private static java.math.BigDecimal amount(SalesOrder order) {
        return order.getTotalAmount() == null ? java.math.BigDecimal.ZERO : order.getTotalAmount();
    }

    private Long currentUserId() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof Long userId) {
            return userId;
        }
        return null;
    }
}
