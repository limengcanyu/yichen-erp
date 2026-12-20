package com.yichen.sales.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.sales.dto.PromiseAttainmentView;
import com.yichen.sales.dto.PromiseLineView;
import com.yichen.sales.entity.SalesDelivery;
import com.yichen.sales.entity.SalesDeliveryItem;
import com.yichen.sales.entity.SalesOrder;
import com.yichen.sales.entity.SalesOrderItem;
import com.yichen.sales.mapper.SalesDeliveryItemMapper;
import com.yichen.sales.mapper.SalesDeliveryMapper;
import com.yichen.sales.mapper.SalesOrderItemMapper;
import com.yichen.sales.mapper.SalesOrderMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 销售承诺达成率与承诺日预警（M29）。
 *
 * <p>两个口径的分界：**达成率看已结案**（发了、看有没有按期），**预警看未结案**（该发还没发），
 * 同一行只落在其中一边。全部实时算，不落表（与采购 {@code delivery-alerts} 一致）。
 *
 * <p>刻意不做 join：跨表一律「单表条件取行 → 按 id 批量取关联表 → 内存归集」。
 * MyBatis-Plus 的租户拦截器给 join 的每张表都拼 {@code tenant_id} 时列名会歧义（两张表都有该列），
 * 绕开它比给每个 join 手写别名条件更可靠。量级由「区间内承诺行 / 未结案承诺行」自然收窄。
 */
@Service
@RequiredArgsConstructor
public class SalesPromiseReportService {

    private static final String STATUS_APPROVED = "APPROVED";
    private static final int DEFAULT_DUE_SOON_DAYS = 3;
    private static final int MAX_DUE_SOON_DAYS = 30;
    /** in 列表分片大小：id 集合可能上千，一次拼太长的 SQL 反而慢 */
    private static final int CHUNK = 500;

    public static final String LINE_OVERDUE = "OVERDUE";
    public static final String LINE_DUE_SOON = "DUE_SOON";
    public static final String LINE_OPEN = "OPEN";
    public static final String LINE_ALL = "ALL";

    private final SalesOrderMapper orderMapper;
    private final SalesOrderItemMapper itemMapper;
    private final SalesDeliveryMapper deliveryMapper;
    private final SalesDeliveryItemMapper deliveryItemMapper;
    private final BaseCustomerMapper customerMapper;
    private final BaseMaterialMapper materialMapper;

    // ---------------- 达成率 ----------------

    /**
     * 区间按 <b>承诺日</b> 归集（不是出库日）：承诺归属哪个月就由哪个月负责，
     * 否则把承诺往后拖一拖，逾期就「跑到下个月」，本月达成率凭空变好。
     */
    public PromiseAttainmentView attainment(LocalDate from, LocalDate to) {
        LocalDate start = from != null ? from : LocalDate.now().minusDays(23);
        LocalDate end = to != null ? to : LocalDate.now().plusDays(7);
        if (start.isAfter(end)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "开始日期不能晚于结束日期");
        }
        LocalDate today = LocalDate.now();
        int dueSoonDays = DEFAULT_DUE_SOON_DAYS;

        List<SalesOrderItem> promised = itemMapper.selectList(new LambdaQueryWrapper<SalesOrderItem>()
                .isNotNull(SalesOrderItem::getPromisedDate)
                .between(SalesOrderItem::getPromisedDate, start, end));
        List<PromiseRow> rows = toRows(promised, dueSoonDays, today);

        int promisedLines = 0;
        int closedLines = 0;
        int onTimeLines = 0;
        int lateLines = 0;
        int openLines = 0;
        int openOverdueLines = 0;
        int openDueSoonLines = 0;
        int noDeliveryDateLines = 0;
        int totalLateDays = 0;
        int maxLateDays = 0;
        int bucket1 = 0;
        int bucket2 = 0;
        int bucket3 = 0;

        for (PromiseRow row : rows) {
            promisedLines++;
            SalesOrderItem item = row.item();
            if (isDelivered(item)) {
                if (row.lastDeliveryDate() == null) {
                    // 已交付却查不到 APPROVED 出库单：既不进分母也不当按期，单列让页面提示
                    noDeliveryDateLines++;
                    continue;
                }
                closedLines++;
                int late = lateDays(row.lastDeliveryDate(), item.getPromisedDate());
                if (late <= 0) {
                    onTimeLines++;
                } else {
                    lateLines++;
                    totalLateDays += late;
                    maxLateDays = Math.max(maxLateDays, late);
                    if (late <= 3) {
                        bucket1++;
                    } else if (late <= 7) {
                        bucket2++;
                    } else {
                        bucket3++;
                    }
                }
            } else {
                openLines++;
                int remain = (int) ChronoUnit.DAYS.between(today, item.getPromisedDate());
                if (remain < 0) {
                    openOverdueLines++;
                } else if (remain <= dueSoonDays) {
                    openDueSoonLines++;
                }
            }
        }

        PromiseAttainmentView view = new PromiseAttainmentView();
        view.setFrom(start);
        view.setTo(end);
        view.setDueSoonDays(dueSoonDays);
        view.setPromisedLines(promisedLines);
        view.setClosedLines(closedLines);
        view.setOnTimeLines(onTimeLines);
        view.setLateLines(lateLines);
        view.setAttainmentRate(closedLines == 0 ? null
                : BigDecimal.valueOf(onTimeLines).divide(BigDecimal.valueOf(closedLines), 4, RoundingMode.HALF_UP));
        view.setAvgLateDays(lateLines == 0 ? null
                : BigDecimal.valueOf(totalLateDays).divide(BigDecimal.valueOf(lateLines), 1, RoundingMode.HALF_UP));
        view.setMaxLateDays(maxLateDays);
        view.setOpenLines(openLines);
        view.setOpenOverdueLines(openOverdueLines);
        view.setOpenDueSoonLines(openDueSoonLines);
        view.setNoDeliveryDateLines(noDeliveryDateLines);
        List<PromiseAttainmentView.LateBucket> buckets = new ArrayList<>();
        buckets.add(new PromiseAttainmentView.LateBucket("1-3", bucket1));
        buckets.add(new PromiseAttainmentView.LateBucket("4-7", bucket2));
        buckets.add(new PromiseAttainmentView.LateBucket("8+", bucket3));
        view.setByLateBucket(buckets);
        return view;
    }

    // ---------------- 承诺行清单（预警） ----------------

    /**
     * 未结案的承诺行清单。**只回未交完的行**：已结案的行归达成率，混进来会让人以为「已发的还在追」。
     *
     * <p>分页在内存里做：先按 SQL 条件收窄（承诺日 + 未交完），再过滤订单状态与关键字。
     * 未结案的承诺行天然是少数（承诺日已过还没发 / N 天内到期 / 还早），量级远小于订单行全表。
     */
    public IPage<PromiseLineView> lines(String status, Integer dueSoonDays, long pageNum, long pageSize, String keyword) {
        LocalDate today = LocalDate.now();
        int days = normalizeDueSoonDays(dueSoonDays);
        String target = normalizeLineStatus(status);

        LambdaQueryWrapper<SalesOrderItem> wrapper = new LambdaQueryWrapper<SalesOrderItem>()
                .isNotNull(SalesOrderItem::getPromisedDate)
                .apply("COALESCE(delivered_qty, 0) < quantity");
        switch (target) {
            case LINE_OVERDUE -> wrapper.lt(SalesOrderItem::getPromisedDate, today);
            case LINE_DUE_SOON -> wrapper.between(SalesOrderItem::getPromisedDate, today, today.plusDays(days));
            case LINE_OPEN -> wrapper.gt(SalesOrderItem::getPromisedDate, today.plusDays(days));
            default -> {
                // ALL：不限承诺日
            }
        }
        wrapper.orderByAsc(SalesOrderItem::getPromisedDate).orderByAsc(SalesOrderItem::getId);

        List<PromiseRow> rows = toRows(itemMapper.selectList(wrapper), days, today);
        List<PromiseLineView> views = toLineViews(rows);
        if (StringUtils.hasText(keyword)) {
            String kw = keyword.trim().toLowerCase();
            views.removeIf(v -> !containsIgnoreCase(v.getOrderNo(), kw)
                    && !containsIgnoreCase(v.getCustomerName(), kw)
                    && !containsIgnoreCase(v.getMaterialCode(), kw)
                    && !containsIgnoreCase(v.getMaterialName(), kw));
        }

        long total = views.size();
        long safePageNum = Math.max(pageNum, 1);
        long safePageSize = pageSize <= 0 ? 20 : pageSize;
        long offset = Math.min((safePageNum - 1) * safePageSize, total);
        int fromIndex = (int) offset;
        int toIndex = (int) Math.min(offset + safePageSize, total);
        Page<PromiseLineView> page = new Page<>(safePageNum, safePageSize, total);
        page.setRecords(fromIndex >= toIndex ? Collections.emptyList() : new ArrayList<>(views.subList(fromIndex, toIndex)));
        return page;
    }

    /**
     * 给销售订单列表做「承诺状态」筛选用：返回满足条件的<b>订单 id</b>。
     *
     * <p>列表分页在库上做，所以必须先算出 id 集合再 {@code IN}——不能先拉全量订单在内存里筛。
     * 调用方拿到空集合时要<b>直接返回空页</b>，不能退化成不筛（否则用户以为筛了其实全量）。
     */
    public Set<Long> orderIdsByPromiseStatus(String promiseStatus, Integer dueSoonDays) {
        if (!StringUtils.hasText(promiseStatus)) {
            return Collections.emptySet();
        }
        LocalDate today = LocalDate.now();
        int days = normalizeDueSoonDays(dueSoonDays);
        LambdaQueryWrapper<SalesOrderItem> wrapper = new LambdaQueryWrapper<SalesOrderItem>()
                .isNotNull(SalesOrderItem::getPromisedDate)
                .apply("COALESCE(delivered_qty, 0) < quantity");
        String target = promiseStatus.trim().toUpperCase();
        switch (target) {
            case LINE_OVERDUE -> wrapper.lt(SalesOrderItem::getPromisedDate, today);
            case LINE_DUE_SOON -> wrapper.between(SalesOrderItem::getPromisedDate, today, today.plusDays(days));
            default -> throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "承诺状态只支持 OVERDUE / DUE_SOON");
        }
        List<SalesOrderItem> items = itemMapper.selectList(wrapper);
        Set<Long> orderIds = new LinkedHashSet<>();
        for (SalesOrderItem item : items) {
            orderIds.add(item.getOrderId());
        }
        return new LinkedHashSet<>(approvedOrders(orderIds).keySet());
    }

    // ---------------- 内部：取数与组装 ----------------

    /**
     * 行 + 订单 + 最后出库日 的组装结果：只保留订单为 APPROVED 的行。
     *
     * <p>订单状态在内存里过滤而不是 join（见类注释）。{@code CLOSED} 是主动放弃履行，
     * 算进达成率会把「主动放弃」判成「违约」，所以这里只认 {@code APPROVED}。
     */
    private List<PromiseRow> toRows(List<SalesOrderItem> items, int dueSoonDays, LocalDate today) {
        if (items == null || items.isEmpty()) {
            return Collections.emptyList();
        }
        Set<Long> orderIds = new LinkedHashSet<>();
        for (SalesOrderItem item : items) {
            orderIds.add(item.getOrderId());
        }
        Map<Long, SalesOrder> orders = approvedOrders(orderIds);
        List<SalesOrderItem> kept = new ArrayList<>();
        for (SalesOrderItem item : items) {
            if (orders.containsKey(item.getOrderId())) {
                kept.add(item);
            }
        }
        Map<Long, LocalDate> lastDelivery = lastDeliveryDates(kept);

        List<PromiseRow> rows = new ArrayList<>(kept.size());
        for (SalesOrderItem item : kept) {
            LocalDate last = lastDelivery.get(item.getId());
            String status = null;
            int overdueDays = 0;
            if (isDelivered(item)) {
                overdueDays = last == null ? 0 : Math.max(lateDays(last, item.getPromisedDate()), 0);
            } else {
                int remain = (int) ChronoUnit.DAYS.between(today, item.getPromisedDate());
                if (remain < 0) {
                    status = LINE_OVERDUE;
                    overdueDays = -remain;
                } else if (remain <= dueSoonDays) {
                    status = LINE_DUE_SOON;
                } else {
                    status = LINE_OPEN;
                }
            }
            rows.add(new PromiseRow(orders.get(item.getOrderId()), item, last, status, overdueDays));
        }
        return rows;
    }

    private List<PromiseLineView> toLineViews(List<PromiseRow> rows) {
        if (rows.isEmpty()) {
            return new ArrayList<>();
        }
        Set<Long> customerIds = new LinkedHashSet<>();
        Set<Long> materialIds = new LinkedHashSet<>();
        for (PromiseRow row : rows) {
            if (row.order().getCustomerId() != null) {
                customerIds.add(row.order().getCustomerId());
            }
            if (row.item().getMaterialId() != null) {
                materialIds.add(row.item().getMaterialId());
            }
        }
        Map<Long, BaseCustomer> customers = new HashMap<>();
        for (List<Long> chunk : chunks(customerIds)) {
            for (BaseCustomer customer : customerMapper.selectBatchIds(chunk)) {
                customers.put(customer.getId(), customer);
            }
        }
        Map<Long, BaseMaterial> materials = new HashMap<>();
        for (List<Long> chunk : chunks(materialIds)) {
            for (BaseMaterial material : materialMapper.selectBatchIds(chunk)) {
                materials.put(material.getId(), material);
            }
        }

        List<PromiseLineView> views = new ArrayList<>(rows.size());
        for (PromiseRow row : rows) {
            SalesOrder order = row.order();
            SalesOrderItem item = row.item();
            PromiseLineView view = new PromiseLineView();
            view.setOrderId(order.getId());
            view.setOrderNo(order.getDocNo());
            view.setOrderDate(order.getOrderDate());
            view.setOrderStatus(order.getStatus());
            view.setCustomerId(order.getCustomerId());
            BaseCustomer customer = customers.get(order.getCustomerId());
            view.setCustomerName(customer == null ? null : customer.getName());
            view.setOrderItemId(item.getId());
            view.setMaterialId(item.getMaterialId());
            BaseMaterial material = materials.get(item.getMaterialId());
            if (material != null) {
                view.setMaterialCode(material.getCode());
                view.setMaterialName(material.getName());
                view.setUnit(material.getUnit());
            }
            view.setQuantity(item.getQuantity());
            view.setDeliveredQty(item.getDeliveredQty() == null ? BigDecimal.ZERO : item.getDeliveredQty());
            view.setDeliveryDate(item.getDeliveryDate());
            view.setPromisedDate(item.getPromisedDate());
            view.setLastDeliveryDate(row.lastDeliveryDate());
            view.setStatus(row.status());
            view.setOverdueDays(row.overdueDays());
            views.add(view);
        }
        return views;
    }

    /** 只回 APPROVED 且未删的订单（逻辑删除由 MyBatis-Plus 自动加 deleted = false） */
    private Map<Long, SalesOrder> approvedOrders(Collection<Long> orderIds) {
        Map<Long, SalesOrder> map = new HashMap<>();
        for (List<Long> chunk : chunks(orderIds)) {
            List<SalesOrder> found = orderMapper.selectList(new LambdaQueryWrapper<SalesOrder>()
                    .in(SalesOrder::getId, chunk)
                    .eq(SalesOrder::getStatus, STATUS_APPROVED));
            for (SalesOrder order : found) {
                map.put(order.getId(), order);
            }
        }
        return map;
    }

    /**
     * 订单行 → 最后一批出库日。
     *
     * <p>只算 {@code status = APPROVED} 的出库单，用 {@code delivery_date} 而不是 {@code audit_time}：
     * 业务事实是「哪天发的货」，审核时间可能是隔天补录，用它会把这单判成逾期、责任人变成录单的人。
     * 同一行分批出库时取<b>最后一批</b>（全部发出那天才算结案）。
     */
    private Map<Long, LocalDate> lastDeliveryDates(Collection<SalesOrderItem> items) {
        Map<Long, LocalDate> result = new HashMap<>();
        if (items == null || items.isEmpty()) {
            return result;
        }
        Set<Long> orderItemIds = new LinkedHashSet<>();
        for (SalesOrderItem item : items) {
            orderItemIds.add(item.getId());
        }

        // 订单行 → 出库单 id（多值：一行可能分批出）
        Map<Long, List<Long>> deliveryIdsByItem = new HashMap<>();
        Set<Long> deliveryIds = new HashSet<>();
        for (List<Long> chunk : chunks(orderItemIds)) {
            List<SalesDeliveryItem> rows = deliveryItemMapper.selectList(new LambdaQueryWrapper<SalesDeliveryItem>()
                    .select(SalesDeliveryItem::getDeliveryId, SalesDeliveryItem::getOrderItemId)
                    .in(SalesDeliveryItem::getOrderItemId, chunk));
            for (SalesDeliveryItem row : rows) {
                if (row.getOrderItemId() == null || row.getDeliveryId() == null) {
                    continue;
                }
                deliveryIdsByItem.computeIfAbsent(row.getOrderItemId(), k -> new ArrayList<>()).add(row.getDeliveryId());
                deliveryIds.add(row.getDeliveryId());
            }
        }
        if (deliveryIds.isEmpty()) {
            return result;
        }

        // 只认 APPROVED 出库单的业务日期
        Map<Long, LocalDate> dateByDelivery = new HashMap<>();
        for (List<Long> chunk : chunks(deliveryIds)) {
            List<SalesDelivery> deliveries = deliveryMapper.selectList(new LambdaQueryWrapper<SalesDelivery>()
                    .select(SalesDelivery::getId, SalesDelivery::getDeliveryDate)
                    .in(SalesDelivery::getId, chunk)
                    .eq(SalesDelivery::getStatus, STATUS_APPROVED));
            for (SalesDelivery delivery : deliveries) {
                dateByDelivery.put(delivery.getId(), delivery.getDeliveryDate());
            }
        }

        for (Map.Entry<Long, List<Long>> entry : deliveryIdsByItem.entrySet()) {
            for (Long deliveryId : entry.getValue()) {
                LocalDate date = dateByDelivery.get(deliveryId);
                if (date == null) {
                    continue;
                }
                result.merge(entry.getKey(), date, (a, b) -> a.isAfter(b) ? a : b);
            }
        }
        return result;
    }

    private boolean isDelivered(SalesOrderItem item) {
        BigDecimal delivered = item.getDeliveredQty() == null ? BigDecimal.ZERO : item.getDeliveredQty();
        BigDecimal quantity = item.getQuantity() == null ? BigDecimal.ZERO : item.getQuantity();
        return quantity.signum() > 0 && delivered.compareTo(quantity) >= 0;
    }

    private int lateDays(LocalDate actual, LocalDate promised) {
        if (actual == null || promised == null) {
            return 0;
        }
        return (int) ChronoUnit.DAYS.between(promised, actual);
    }

    private int normalizeDueSoonDays(Integer dueSoonDays) {
        if (dueSoonDays == null) {
            return DEFAULT_DUE_SOON_DAYS;
        }
        if (dueSoonDays < 1 || dueSoonDays > MAX_DUE_SOON_DAYS) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "临期天数必须在 1-" + MAX_DUE_SOON_DAYS + " 之间");
        }
        return dueSoonDays;
    }

    private String normalizeLineStatus(String status) {
        if (!StringUtils.hasText(status)) {
            return LINE_OVERDUE;
        }
        String value = status.trim().toUpperCase();
        if (!LINE_OVERDUE.equals(value) && !LINE_DUE_SOON.equals(value)
                && !LINE_OPEN.equals(value) && !LINE_ALL.equals(value)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "状态只支持 OVERDUE / DUE_SOON / OPEN / ALL");
        }
        return value;
    }

    private boolean containsIgnoreCase(String source, String lowerKeyword) {
        return source != null && source.toLowerCase().contains(lowerKeyword);
    }

    private List<List<Long>> chunks(Collection<Long> ids) {
        List<List<Long>> result = new ArrayList<>();
        if (ids == null || ids.isEmpty()) {
            return result;
        }
        List<Long> buffer = new ArrayList<>(CHUNK);
        for (Long id : ids) {
            if (id == null) {
                continue;
            }
            buffer.add(id);
            if (buffer.size() >= CHUNK) {
                result.add(buffer);
                buffer = new ArrayList<>(CHUNK);
            }
        }
        if (!buffer.isEmpty()) {
            result.add(buffer);
        }
        return result;
    }

    /** 一行承诺行的组装结果（未结案行的 status 才有值） */
    private record PromiseRow(SalesOrder order, SalesOrderItem item,
                              LocalDate lastDeliveryDate, String status, int overdueDays) {
    }
}
