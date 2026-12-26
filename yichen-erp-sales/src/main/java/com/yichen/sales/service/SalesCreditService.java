package com.yichen.sales.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.ReceivableCreditSnapshot;
import com.yichen.finance.entity.FinReceivable;
import com.yichen.finance.service.CustomerCreditQueryService;
import com.yichen.sales.dto.CreditCheckResult;
import com.yichen.sales.dto.CreditViewPage;
import com.yichen.sales.dto.CreditViewRow;
import com.yichen.sales.entity.SalesCreditRelease;
import com.yichen.sales.entity.SalesOrder;
import com.yichen.sales.entity.SalesOrderItem;
import com.yichen.sales.mapper.SalesDeliveryItemMapper;
import com.yichen.sales.mapper.SalesOrderItemMapper;
import com.yichen.sales.mapper.SalesOrderMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 客户信用额度与逾期管控（M47）。
 *
 * <p><b>敞口</b>（设计 §5①）= 未结应收（finance 侧算）+ 已审核未交订单金额（本类算）。
 * 两段缺一不可：只算应收会让「下单阶段」敞口恒为 0，客户能先把订单占满交期再慢慢等货。</p>
 *
 * <p><b>三个检查点</b>（设计 R3）：销售订单 submit（预检）、销售订单 markApproved（防期间变化）、
 * 销售出库 markApproved（真正发货）。草稿不查、在审不占额度。</p>
 *
 * <p><b>软校验</b>：读 → 判，不加锁（设计 §5⑧）。并发两单同时提交最多超限一笔金额，
 * 这与 SAP 的信用检查同构——强一致要靠锁客户行，代价是下单串行化，不做。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SalesCreditService {

    /** IN 分片：与项目其它批量查询一致 */
    private static final int IN_CHUNK = 500;
    /** 视图一次最多参与计算的客户数（设计 §5⑦：客户量级几百，超了提示收窄） */
    private static final int CUSTOMER_SCAN_LIMIT = 2000;

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private final BaseCustomerMapper customerMapper;
    private final SalesOrderMapper orderMapper;
    private final SalesOrderItemMapper orderItemMapper;
    private final SalesDeliveryItemMapper deliveryItemMapper;
    private final CustomerCreditQueryService creditQuery;
    /** 信用放行（M103）：懒解析，避免本类与 CreditReleaseService 构造环（坑 29） */
    private final ObjectProvider<CreditReleaseService> creditReleaseProvider;

    // ==================== 对外：三道闸 ====================

    /**
     * 硬校验入口：超限/逾期即抛 {@code 30005}，{@code WARN} 级别放行并记日志。
     *
     * @param amount        本次新增占用（订单审核 = 本单 totalAmount；出库审核 = 0，见设计 §5②）
     * @param excludeOrderId 需要从「未交订单」里排除的订单（订单自身，防双算）
     */
    public void assertAllowed(Long customerId, BigDecimal amount, Long excludeOrderId) {
        assertAllowed(customerId, amount, excludeOrderId, null);
    }

    /**
     * 带信用放行单的硬校验（M103）：{@code releaseOrderId} 是本单来源订单，
     * 该订单有「审批通过且未过期」的放行单时，只跳过<b>额度超限</b>这一条（D2），逾期照拦。
     *
     * <p>参数是显式的、由调用方传，而不是让调用方自己判断要不要跳过——三道闸只有一个入口，
     * 判定才只有一份。出库传 {@code delivery.getOrderId()}（M44 起出库单头级一对一来源订单）。</p>
     */
    public void assertAllowed(Long customerId, BigDecimal amount, Long excludeOrderId, Long releaseOrderId) {
        // 客户已归档（逻辑删除）时跳过信用管控：这是历史单据补录，不是新交易，不能 500。
        // 与 M38「客户查不到 → 账期退到 30 天、出库照常」同一条口径；
        // 预检接口 check() 仍要求客户存在（那里用户是主动查一个客户，查不到就该报错）。
        if (customerId == null || customerMapper.selectById(customerId) == null) {
            log.info("客户不存在或已归档，跳过信用检查：customerId={}", customerId);
            return;
        }
        CreditCheckResult r = check(customerId, amount, excludeOrderId);
        if (r.isAllowed()) {
            if ("WARN".equals(r.getLevel())) {
                log.info("客户信用超额放行（WARN）：customerId={} 额度={} 已占用={} 本单={} 超出={}",
                        customerId, money(r.getLimitAmount()), money(r.getExposure()),
                        money(amount), money(r.getExposure().add(nz(amount)).subtract(nz(r.getLimitAmount()))));
            }
            return;
        }
        // 逾期不可放行：放行单解决的是「这一单额度不够」，不是「客户不还钱」
        if (!"OVERDUE".equals(r.getLevel())) {
            SalesCreditRelease release = effectiveRelease(releaseOrderId);
            if (release != null) {
                log.info("信用放行单命中：docNo={} orderId={} 客户={} 本单={} 已占用={} 额度={}",
                        release.getDocNo(), releaseOrderId, customerId, money(amount),
                        money(r.getExposure()), money(r.getLimitAmount()));
                return;
            }
        }
        String message = r.getMessage();
        if ("OVERDUE".equals(r.getLevel()) && effectiveRelease(releaseOrderId) != null) {
            message = message + "（本单持有放行单，但放行不豁免逾期）";
        }
        throw new BusinessException(ErrorCode.CREDIT_LIMIT_EXCEEDED, message);
    }

    /**
     * 该订单是否有生效放行单。用 {@link ObjectProvider} 懒解析：{@code CreditReleaseService} 反过来要
     * 依赖本类做预检，构造期互相注入会直接 {@code BeanCurrentlyInCreationException}（坑 29）。
     */
    private SalesCreditRelease effectiveRelease(Long orderId) {
        if (orderId == null) {
            return null;
        }
        CreditReleaseService service = creditReleaseProvider.getIfAvailable();
        return service == null ? null : service.findEffective(orderId);
    }

    // ==================== 预检 ====================

    public CreditCheckResult check(Long customerId, BigDecimal amount, Long excludeOrderId) {
        BaseCustomer customer = requireCustomer(customerId);
        ReceivableCreditSnapshot ar = creditQuery.creditOf(customerId);
        BigDecimal openOrder = openOrderAmounts(List.of(customerId), excludeOrderId)
                .getOrDefault(customerId, BigDecimal.ZERO);
        return judge(customer, ar, openOrder, nz(amount));
    }

    private CreditCheckResult judge(BaseCustomer customer, ReceivableCreditSnapshot ar,
                                    BigDecimal openOrder, BigDecimal add) {
        BigDecimal unsettled = nz(ar.getUnsettledAmount());
        BigDecimal exposure = unsettled.add(nz(openOrder));
        BigDecimal limit = nz(customer.getCreditLimit());
        int overdueDays = ar.getMaxOverdueDays() == null ? 0 : ar.getMaxOverdueDays();
        int overdueCount = ar.getOverdueCount() == null ? 0 : ar.getOverdueCount();
        BigDecimal overdueAmount = nz(ar.getOverdueAmount());
        int threshold = customer.getCreditOverdueDays() == null ? 0 : customer.getCreditOverdueDays();

        CreditCheckResult r = new CreditCheckResult();
        r.setLimitAmount(limit);
        r.setExposure(exposure);
        r.setOverdueDays(overdueDays);
        r.setOverdueAmount(overdueAmount);
        r.setOverdueCount(overdueCount);
        r.setAvailable(limit.signum() > 0 ? limit.subtract(exposure) : null);

        // R2 逾期优先判：它是显式配置的硬阈值，与 WARN/BLOCK 无关（设计 §3）
        if (threshold > 0 && overdueDays >= threshold) {
            r.setAllowed(false);
            r.setLevel("OVERDUE");
            r.setMessage("客户有 " + overdueCount + " 笔逾期应收、逾期金额 ¥" + money(overdueAmount)
                    + "，最长逾期 " + overdueDays + " 天，已达阻断阈值 " + threshold
                    + " 天：请先催款核销，或调大该客户的逾期阈值后再下单");
            return r;
        }

        // R1 额度：0 = 不控（SAP：未维护额度即不检查）
        if (limit.signum() <= 0) {
            r.setAllowed(true);
            r.setLevel("NONE");
            r.setMessage("该客户未设信用额度，不控");
            return r;
        }

        BigDecimal after = exposure.add(add);
        if (after.compareTo(limit) <= 0) {
            r.setAllowed(true);
            r.setLevel("OK");
            r.setMessage("额度内：可用 ¥" + money(limit.subtract(exposure)));
            return r;
        }

        String detail = "额度 ¥" + money(limit) + "、已占用 ¥" + money(exposure)
                + "、本单 ¥" + money(add) + "、超出 ¥" + money(after.subtract(limit));
        if ("WARN".equals(customer.getCreditCheck())) {
            r.setAllowed(true);
            r.setLevel("WARN");
            r.setMessage("已超信用额度（" + detail + "），按「提示」级别本次仍可提交");
        } else {
            r.setAllowed(false);
            r.setLevel("BLOCK");
            r.setMessage("超出客户信用额度（" + detail + "）：请先催款核销，或调大该客户额度");
        }
        return r;
    }

    // ==================== 视图 ====================

    /**
     * 信用视图（§7.1）。过滤依赖算出来的敞口，所以「取客户 → 批量聚合 → 内存拼装 → 过滤 → 内存分页」，
     * 不到 SQL 里分页（否则第 2 页可能只剩 3 条，设计 §5⑦）。
     */
    public CreditViewPage view(long pageNum, long pageSize, String keyword, boolean onlyOver, boolean onlyOverdue) {
        LambdaQueryWrapper<BaseCustomer> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            wrapper.and(w -> w.like(BaseCustomer::getCode, keyword)
                    .or().like(BaseCustomer::getName, keyword));
        }
        wrapper.orderByAsc(BaseCustomer::getCode).last("LIMIT " + (CUSTOMER_SCAN_LIMIT + 1));
        List<BaseCustomer> customers = customerMapper.selectList(wrapper);

        boolean truncated = customers.size() > CUSTOMER_SCAN_LIMIT;
        if (truncated) {
            customers = new ArrayList<>(customers.subList(0, CUSTOMER_SCAN_LIMIT));
        }

        CreditViewPage page = new CreditViewPage();
        page.setTruncated(truncated);
        if (customers.isEmpty()) {
            page.setRecords(List.of());
            page.setTotal(0);
            return page;
        }

        List<Long> ids = customers.stream().map(BaseCustomer::getId).toList();
        Map<Long, ReceivableCreditSnapshot> arMap = creditQuery.creditsOf(ids);
        Map<Long, BigDecimal> openMap = openOrderAmounts(ids, null);

        List<CreditViewRow> rows = new ArrayList<>();
        for (BaseCustomer c : customers) {
            CreditViewRow row = toRow(c, arMap.get(c.getId()), openMap.getOrDefault(c.getId(), BigDecimal.ZERO));
            rows.add(row);
        }
        if (onlyOver) {
            rows.removeIf(r -> r.getUsageRate() == null || r.getUsageRate().compareTo(HUNDRED) <= 0);
        }
        if (onlyOverdue) {
            rows.removeIf(r -> r.getMaxOverdueDays() == null || r.getMaxOverdueDays() <= 0);
        }

        page.setTotal(rows.size());
        long from = Math.min(Math.max(pageNum - 1, 0) * Math.max(pageSize, 1), rows.size());
        long to = Math.min(from + Math.max(pageSize, 1), rows.size());
        page.setRecords(new ArrayList<>(rows.subList((int) from, (int) to)));
        return page;
    }

    /** 单客户明细（§7.2）：快照 + 未结应收 + 未交订单 */
    public CreditViewRow.Detail detail(Long customerId) {
        BaseCustomer customer = requireCustomer(customerId);
        ReceivableCreditSnapshot ar = creditQuery.creditOf(customerId);
        BigDecimal openOrder = openOrderAmounts(List.of(customerId), null)
                .getOrDefault(customerId, BigDecimal.ZERO);

        CreditViewRow.Detail detail = new CreditViewRow.Detail();
        detail.setSnapshot(toRow(customer, ar, openOrder));

        LocalDate today = LocalDate.now();
        List<CreditViewRow.ReceivableRow> receivables = new ArrayList<>();
        for (FinReceivable f : creditQuery.openReceivables(customerId)) {
            CreditViewRow.ReceivableRow row = new CreditViewRow.ReceivableRow();
            row.setDocNo(f.getDocNo());
            row.setBizNo(f.getBizNo());
            row.setDueDate(f.getDueDate());
            row.setAmount(nz(f.getAmount()));
            row.setSettledAmount(nz(f.getSettledAmount()));
            row.setUnsettled(nz(f.getAmount()).subtract(nz(f.getSettledAmount())));
            row.setStatus(f.getStatus());
            row.setOverdueDays(f.getDueDate() != null && f.getDueDate().isBefore(today)
                    ? (int) ChronoUnit.DAYS.between(f.getDueDate(), today) : 0);
            receivables.add(row);
        }
        detail.setReceivables(receivables);
        detail.setOpenOrders(openOrderRows(customerId));
        return detail;
    }

    // ==================== 内部：订单余量 ====================

    /**
     * 已审核订单的「未交金额」按客户汇总（可排除指定订单）。
     *
     * <p>剩余量 = {@code quantity − delivered_qty + Σ returned_qty}（坑 51：退货不回减 delivered_qty，
     * 净额在读取侧算），金额 = 剩余量 × 订单行单价。刻意**不做 join**——租户拦截器会给 join 的每张表
     * 拼 tenant_id 造成歧义，统一「单表条件取行 → 按 id 批量取关联 → 内存归集」（M29 同策略）。</p>
     */
    private Map<Long, BigDecimal> openOrderAmounts(Collection<Long> customerIds, Long excludeOrderId) {
        Map<Long, BigDecimal> result = new HashMap<>();
        List<Long> ids = customerIds == null ? List.of()
                : customerIds.stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return result;
        }

        List<SalesOrder> orders = new ArrayList<>();
        for (List<Long> chunk : chunks(ids)) {
            orders.addAll(orderMapper.selectList(new LambdaQueryWrapper<SalesOrder>()
                    .in(SalesOrder::getCustomerId, chunk)
                    .eq(SalesOrder::getStatus, "APPROVED")));
        }
        if (excludeOrderId != null) {
            orders.removeIf(o -> excludeOrderId.equals(o.getId()));
        }
        if (orders.isEmpty()) {
            return result;
        }

        Map<Long, Long> orderToCustomer = new HashMap<>();
        for (SalesOrder o : orders) {
            orderToCustomer.put(o.getId(), o.getCustomerId());
        }
        Map<Long, Remain> perOrder = remainingByOrder(orderToCustomer.keySet());
        for (Map.Entry<Long, Long> e : orderToCustomer.entrySet()) {
            Remain remain = perOrder.get(e.getKey());
            if (remain != null && remain.amount().signum() != 0) {
                result.merge(e.getValue(), remain.amount(), BigDecimal::add);
            }
        }
        return result;
    }

    /**
     * 订单 id → 未交余量（金额 + 还有剩余量的行数）。
     *
     * <p><b>剩余量 = quantity − delivered_qty，刻意不认 returned_qty</b>（设计 §5③ 修订）：
     * 退货意味着「这笔生意缩水了」，客户欠的钱（应收）与我方还欠他的货（订单余量）同时减少，
     * 额度必须真实释放。M44 的 {@code allowableToDeliver} 认 returned_qty 是<b>履行口径</b>
     * （退回的货允许补发），信用是<b>金额风险口径</b>，两者口径刻意不同——混用会让
     * 「退了 40 的货，额度还被占着 40」这种销售无法理解的现象出现。</p>
     *
     * <p>只算剩余量 &gt; 0 的行：全部发完的订单不进敞口（否则已发货会被记两次）。</p>
     */
    private Map<Long, Remain> remainingByOrder(Collection<Long> orderIds) {
        Map<Long, Remain> perOrder = new HashMap<>();
        if (orderIds == null || orderIds.isEmpty()) {
            return perOrder;
        }
        List<SalesOrderItem> items = new ArrayList<>();
        for (List<Long> chunk : chunks(orderIds)) {
            items.addAll(orderItemMapper.selectList(new LambdaQueryWrapper<SalesOrderItem>()
                    .in(SalesOrderItem::getOrderId, chunk)));
        }
        for (SalesOrderItem item : items) {
            BigDecimal remain = nz(item.getQuantity()).subtract(nz(item.getDeliveredQty()));
            if (remain.signum() <= 0) {
                continue;
            }
            BigDecimal amount = remain.multiply(nz(item.getPrice()));
            Remain acc = perOrder.computeIfAbsent(item.getOrderId(), k -> new Remain(BigDecimal.ZERO, 0));
            perOrder.put(item.getOrderId(), new Remain(acc.amount().add(amount), acc.lines() + 1));
        }
        return perOrder;
    }

    /** 单客户的未交订单明细（点击行为，逐单算；订单数天然少） */
    private List<CreditViewRow.OpenOrderRow> openOrderRows(Long customerId) {
        List<SalesOrder> orders = orderMapper.selectList(new LambdaQueryWrapper<SalesOrder>()
                .eq(SalesOrder::getCustomerId, customerId)
                .eq(SalesOrder::getStatus, "APPROVED")
                .orderByDesc(SalesOrder::getOrderDate));
        List<CreditViewRow.OpenOrderRow> rows = new ArrayList<>();
        if (orders.isEmpty()) {
            return rows;
        }
        Map<Long, Remain> perOrder = remainingByOrder(orders.stream().map(SalesOrder::getId).toList());
        for (SalesOrder o : orders) {
            Remain remain = perOrder.get(o.getId());
            if (remain == null || remain.amount().signum() <= 0) {
                continue;
            }
            CreditViewRow.OpenOrderRow row = new CreditViewRow.OpenOrderRow();
            row.setDocNo(o.getDocNo());
            row.setOrderDate(o.getOrderDate());
            row.setTotalAmount(nz(o.getTotalAmount()));
            row.setRemainingAmount(remain.amount());
            row.setRemainingLines(remain.lines());
            rows.add(row);
        }
        return rows;
    }

    /** 订单未交余量聚合结果：金额 + 还有剩余量的行数 */
    private record Remain(BigDecimal amount, int lines) {
    }

    // ==================== 内部：工具 ====================

    private CreditViewRow toRow(BaseCustomer c, ReceivableCreditSnapshot ar, BigDecimal openOrder) {
        CreditViewRow row = new CreditViewRow();
        row.setCustomerId(c.getId());
        row.setCode(c.getCode());
        row.setName(c.getName());
        row.setCreditLimit(nz(c.getCreditLimit()));
        row.setCreditCheck(c.getCreditCheck() == null ? "BLOCK" : c.getCreditCheck());
        row.setCreditOverdueDays(c.getCreditOverdueDays() == null ? 0 : c.getCreditOverdueDays());
        row.setCreditDays(c.getCreditDays());
        if (ar != null) {
            row.setUnsettledAmount(nz(ar.getUnsettledAmount()));
            row.setOverdueAmount(nz(ar.getOverdueAmount()));
            row.setOverdueCount(ar.getOverdueCount() == null ? 0 : ar.getOverdueCount());
            row.setMaxOverdueDays(ar.getMaxOverdueDays() == null ? 0 : ar.getMaxOverdueDays());
            row.setOpenReceivableCount(ar.getOpenCount() == null ? 0 : ar.getOpenCount());
        } else {
            row.setUnsettledAmount(BigDecimal.ZERO);
            row.setOverdueAmount(BigDecimal.ZERO);
            row.setOverdueCount(0);
            row.setMaxOverdueDays(0);
            row.setOpenReceivableCount(0);
        }
        row.setOpenOrderAmount(nz(openOrder));
        BigDecimal exposure = row.getUnsettledAmount().add(row.getOpenOrderAmount());
        row.setExposure(exposure);
        BigDecimal limit = row.getCreditLimit();
        if (limit.signum() > 0) {
            row.setAvailable(limit.subtract(exposure));
            row.setUsageRate(exposure.multiply(HUNDRED).divide(limit, 2, RoundingMode.HALF_UP));
        }
        return row;
    }

    private BaseCustomer requireCustomer(Long customerId) {
        if (customerId == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "客户不能为空");
        }
        BaseCustomer customer = customerMapper.selectById(customerId);
        if (customer == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "客户不存在");
        }
        return customer;
    }

    private static List<List<Long>> chunks(Collection<Long> ids) {
        List<Long> list = ids.stream().filter(Objects::nonNull).distinct().toList();
        List<List<Long>> chunks = new ArrayList<>();
        for (int from = 0; from < list.size(); from += IN_CHUNK) {
            chunks.add(list.subList(from, Math.min(from + IN_CHUNK, list.size())));
        }
        return chunks;
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static String money(BigDecimal v) {
        return nz(v).setScale(2, RoundingMode.HALF_UP).toPlainString();
    }
}
