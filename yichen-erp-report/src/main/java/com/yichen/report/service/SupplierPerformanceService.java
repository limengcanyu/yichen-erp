package com.yichen.report.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.purchase.entity.PurchaseOrder;
import com.yichen.purchase.entity.PurchaseOrderItem;
import com.yichen.purchase.entity.PurchasePriceAgreement;
import com.yichen.purchase.entity.PurchaseReceive;
import com.yichen.purchase.entity.PurchaseReceiveItem;
import com.yichen.purchase.entity.PurchaseReturn;
import com.yichen.purchase.mapper.PurchaseOrderItemMapper;
import com.yichen.purchase.mapper.PurchaseOrderMapper;
import com.yichen.purchase.mapper.PurchasePriceAgreementMapper;
import com.yichen.purchase.mapper.PurchaseReceiveItemMapper;
import com.yichen.purchase.mapper.PurchaseReceiveMapper;
import com.yichen.purchase.mapper.PurchaseReturnMapper;
import com.yichen.report.dto.SupplierDeviationRow;
import com.yichen.report.dto.SupplierLateRow;
import com.yichen.report.dto.SupplierPerformanceResponse;
import com.yichen.report.dto.SupplierPerformanceRow;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 供应商绩效评分卡（M137，设计见 {@code docs/supplier-performance-design.md}）。
 *
 * <p>三条口径决定了这张表有没有用：</p>
 * <ol>
 *   <li><b>只有「填了承诺交期、且期间内有入库」的订单行才算准时率的分母</b>（D3/D4）。
 *       真机 85 行订单明细里只有 21% 填了交期，把其余当「准时」是自欺、当「逾期」是冤枉，
 *       所以它们单独计 {@code noDueRows} 并在页面提示去补交期。</li>
 *   <li><b>一行只判一次</b>（D5）：拆 5 批到货的行，只看<b>首批</b>是否晚于交期，
 *       否则拆批越多准时率越好看。首批准时但至今收不齐且交期已过，仍算逾期（PARTIAL_LATE）。</li>
 *   <li><b>价格偏差只跟「真有协议价」的行比</b>（D6）：基准价取订单行 {@code agreement_price} 快照，
 *       为空才回查协议表；两者都没有的行单独计 {@code noAgreementRows}——把「没签协议」当 0 偏差，
 *       等于让偏差率被一堆无基准行稀释成「看起来都挺好」。</li>
 * </ol>
 *
 * <p>整张表实时算、不落库（D1）：它是读多写零的分析口径，落库就要处理重算与历史口径漂移。</p>
 */
@Service
@RequiredArgsConstructor
public class SupplierPerformanceService {

    /** 默认窗口：与 M136 最近成交一致，90 天 */
    private static final int DEFAULT_DAYS = 90;

    /** 下钻明细最多给 5 条（页面是抽屉，不是明细账） */
    private static final int DETAIL_LIMIT = 5;

    /** 有效入库行少于这个数就标「样本不足」 */
    private static final int SAMPLE_THRESHOLD = 5;

    /** 偏差明细只收「差过 1%」的行，免得抽屉里全是四舍五入的 0 */
    private static final BigDecimal DEVIATION_DETAIL_FLOOR = new BigDecimal("0.01");

    /** 权重：交付 40 / 价格 30 / 退货 30（D9 固定不配置） */
    private static final BigDecimal W_DELIVERY = new BigDecimal("0.4");
    private static final BigDecimal W_PRICE = new BigDecimal("0.3");
    private static final BigDecimal W_RETURN = new BigDecimal("0.3");

    private final PurchaseReceiveMapper receiveMapper;
    private final PurchaseReceiveItemMapper receiveItemMapper;
    private final PurchaseOrderItemMapper orderItemMapper;
    private final PurchaseOrderMapper orderMapper;
    private final PurchaseReturnMapper returnMapper;
    private final PurchasePriceAgreementMapper agreementMapper;
    private final BaseSupplierMapper supplierMapper;
    private final BaseMaterialMapper materialMapper;

    public SupplierPerformanceResponse performance(LocalDate from, LocalDate to, Long supplierId) {
        LocalDate today = LocalDate.now();
        LocalDate end = to == null ? today : to;
        if (end.isAfter(today)) {
            // 未来区间没有意义：不给「空的未来」当结论（坑 68 的同款：右端点一律 cap 到今天）
            end = today;
        }
        LocalDate start = from == null ? end.minusDays(DEFAULT_DAYS) : from;
        if (start.isAfter(end)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "开始日期不能晚于结束日期");
        }

        SupplierPerformanceResponse resp = new SupplierPerformanceResponse();
        resp.setFrom(start);
        resp.setTo(end);
        resp.setDays((int) ChronoUnit.DAYS.between(start, end) + 1);

        // ---------- 期间内已过账入库（按入库日期归期，D2）
        List<PurchaseReceive> heads = receiveMapper.selectList(new LambdaQueryWrapper<PurchaseReceive>()
                .eq(PurchaseReceive::getStatus, "APPROVED")
                .between(PurchaseReceive::getReceiveDate, start, end)
                .eq(supplierId != null, PurchaseReceive::getSupplierId, supplierId));
        Map<Long, PurchaseReceive> headMap = heads.stream()
                .collect(Collectors.toMap(PurchaseReceive::getId, Function.identity(), (a, b) -> a));
        // 期间一笔入库都没有时不能直接返回空表：报表要能回答「我下了单、货还没到」，
        // 未收行（openRows）与退货行都要照常统计（用例 openNotCountedAsLate）
        List<PurchaseReceiveItem> items = headMap.isEmpty() ? List.of()
                : receiveItemMapper.selectList(new LambdaQueryWrapper<PurchaseReceiveItem>()
                        .in(PurchaseReceiveItem::getReceiveId, new ArrayList<>(headMap.keySet())));

        // ---------- 被这些入库行涉及的订单行（拿承诺交期 / 协议价快照 / 订购量）
        List<Long> orderItemIds = items.stream().map(PurchaseReceiveItem::getOrderItemId)
                .filter(Objects::nonNull).distinct().collect(Collectors.toList());
        Map<Long, PurchaseOrderItem> orderItemMap = orderItemIds.isEmpty() ? Map.of()
                : orderItemMapper.selectBatchIds(orderItemIds).stream()
                        .collect(Collectors.toMap(PurchaseOrderItem::getId, Function.identity(), (a, b) -> a));
        Map<Long, String> orderDocNoMap = orderDocNos(orderItemMap);
        Map<Long, BaseMaterial> materialMap = materialMap(items, orderItemMap);

        // ---------- 首次入库日：必须查「该订单行的全部入库」，不能只看期间内（D3 时点口径）
        Map<Long, LocalDate> firstReceive = firstReceiveDates(orderItemIds);

        Map<Long, SupplierPerformanceRow> rows = new HashMap<>();
        Map<Long, List<SupplierLateRow>> lateItems = new HashMap<>();
        Map<Long, List<SupplierDeviationRow>> devItems = new HashMap<>();
        // 请求级去重集合：一行只判一次（D5）。绝不能用成员变量——那会让下一次请求读到上一次的判定结果
        Map<Long, Set<Long>> judgedOrderItem = new HashMap<>();
        Map<Long, Set<Long>> noDueSeen = new HashMap<>();

        for (PurchaseReceiveItem item : items) {
            PurchaseReceive head = headMap.get(item.getReceiveId());
            if (head == null) {
                continue;
            }
            SupplierPerformanceRow row = rows.computeIfAbsent(head.getSupplierId(), this::newRow);
            BigDecimal qty = zero(item.getQuantity());
            BigDecimal amount = item.getAmount() == null ? zero(item.getPrice()).multiply(qty) : item.getAmount();
            row.setReceiptAmount(row.getReceiptAmount().add(amount));

            PurchaseOrderItem orderItem = item.getOrderItemId() == null ? null : orderItemMap.get(item.getOrderItemId());
            // ---- 价格偏差（D6）
            AgreementBase base = agreementBase(head.getSupplierId(), item, orderItem, head.getReceiveDate());
            if (base == null) {
                row.setNoAgreementRows(row.getNoAgreementRows() + 1);
            } else {
                row.setComparedRows(row.getComparedRows() + 1);
                row.setActualAmount(row.getActualAmount().add(amount));
                row.setBaseAmount(row.getBaseAmount().add(base.price.multiply(qty)));
                SupplierDeviationRow dev = deviationRow(head, item, base, qty, materialMap);
                if (dev.getDeviationRate().abs().compareTo(DEVIATION_DETAIL_FLOOR) >= 0) {
                    devItems.computeIfAbsent(head.getSupplierId(), k -> new ArrayList<>()).add(dev);
                }
            }

            // ---- 交付（D3/D4/D5）：一行只判一次
            if (orderItem == null || orderItem.getDeliveryDate() == null) {
                if (orderItem != null) {
                    // 没有承诺交期：不进分母，单独计数（D4）；一张单多行入库只算一次
                    if (noDueSeen.computeIfAbsent(head.getSupplierId(), k -> new LinkedHashSet<>())
                            .add(orderItem.getId())) {
                        row.setNoDueRows(row.getNoDueRows() + 1);
                    }
                } else {
                    row.setNoDueRows(row.getNoDueRows() + 1);
                }
                continue;
            }
            if (judgedOrderItem.computeIfAbsent(head.getSupplierId(), k -> new LinkedHashSet<>()).add(orderItem.getId())) {
                judgeDelivery(row, orderItem, firstReceive.get(orderItem.getId()), today,
                        orderDocNoMap, materialMap,
                        lateItems.computeIfAbsent(head.getSupplierId(), k -> new ArrayList<>()));
            }
        }

        // ---- 至今一笔未收的行（不算逾期，单独提示，用例 6）
        countOpenRows(rows, start, end, supplierId, today);

        // ---- 退货（D7）
        fillReturns(rows, start, end, supplierId);

        // ---- 汇总 + 评分 + 名称
        List<SupplierPerformanceRow> list = new ArrayList<>(rows.values());
        fillSupplierNames(list);
        list.forEach(r -> {
            r.setLateItems(topLate(lateItems.get(r.getSupplierId())));
            r.setDeviationItems(topDeviation(devItems.get(r.getSupplierId())));
            score(r);
        });
        list.sort(Comparator.comparing((SupplierPerformanceRow r) -> r.getTotalScore() == null
                        ? BigDecimal.valueOf(-1) : r.getTotalScore()).reversed()
                .thenComparing(SupplierPerformanceRow::getReceiptAmount, Comparator.reverseOrder()));
        resp.setRows(list);
        return fillSummary(resp);
    }

    // ------------------------------------------------------------------ 交付判定

    /**
     * 一行订单的交付判定（D3/D5）：
     * <ul>
     *   <li>首批晚于交期 → LATE；</li>
     *   <li>首批准时，但至今「已收&lt;订购」且交期已过 → PARTIAL_LATE（剩余量实际上已经晚了）；</li>
     *   <li>否则 → 准时。</li>
     * </ul>
     */
    private void judgeDelivery(SupplierPerformanceRow row, PurchaseOrderItem orderItem, LocalDate first,
                               LocalDate today, Map<Long, String> orderDocNoMap,
                               Map<Long, BaseMaterial> materialMap, List<SupplierLateRow> detail) {
        LocalDate due = orderItem.getDeliveryDate();
        BigDecimal quantity = zero(orderItem.getQuantity());
        BigDecimal received = zero(orderItem.getReceivedQty());
        boolean shortAndOverdue = received.compareTo(quantity) < 0 && due.isBefore(today);

        if (first == null) {
            // 期间内没有该行的入库却进了这里，说明订单行来自别的入库行；保守按「未判定」处理
            return;
        }
        row.setDueRows(row.getDueRows() + 1);
        if (first.isAfter(due)) {
            row.setLateRows(row.getLateRows() + 1);
            detail.add(lateRow(orderItem, first, (int) ChronoUnit.DAYS.between(due, first), "LATE",
                    orderDocNoMap, materialMap));
        } else if (shortAndOverdue) {
            row.setLateRows(row.getLateRows() + 1);
            row.setPartialLateRows(row.getPartialLateRows() + 1);
            detail.add(lateRow(orderItem, first, (int) ChronoUnit.DAYS.between(due, today), "PARTIAL_LATE",
                    orderDocNoMap, materialMap));
        } else {
            row.setOnTimeRows(row.getOnTimeRows() + 1);
        }
    }

    private SupplierLateRow lateRow(PurchaseOrderItem orderItem, LocalDate first, int daysLate, String reason,
                                    Map<Long, String> orderDocNoMap, Map<Long, BaseMaterial> materialMap) {
        SupplierLateRow r = new SupplierLateRow();
        r.setOrderDocNo(orderDocNoMap.get(orderItem.getOrderId()));
        fillMaterial(r, materialMap.get(orderItem.getMaterialId()));
        r.setDueDate(orderItem.getDeliveryDate());
        r.setFirstReceiveDate(first);
        r.setDaysLate(daysLate);
        r.setQuantity(zero(orderItem.getQuantity()));
        r.setReceivedQty(zero(orderItem.getReceivedQty()));
        r.setReason(reason);
        return r;
    }

    /** 至今一笔未收的行：按交期归期，只提示、不进准时率（用例 6） */
    private void countOpenRows(Map<Long, SupplierPerformanceRow> rows, LocalDate start, LocalDate end,
                               Long supplierId, LocalDate today) {
        List<PurchaseOrderItem> pending = orderItemMapper.selectList(new LambdaQueryWrapper<PurchaseOrderItem>()
                .between(PurchaseOrderItem::getDeliveryDate, start, end)
                .apply("COALESCE(received_qty, 0) < quantity"));
        if (pending.isEmpty()) {
            return;
        }
        Map<Long, PurchaseOrder> orders = orderMapper.selectBatchIds(
                        pending.stream().map(PurchaseOrderItem::getOrderId).filter(Objects::nonNull)
                                .distinct().collect(Collectors.toList()))
                .stream().collect(Collectors.toMap(PurchaseOrder::getId, Function.identity(), (a, b) -> a));
        for (PurchaseOrderItem item : pending) {
            PurchaseOrder order = orders.get(item.getOrderId());
            if (order == null || (supplierId != null && !supplierId.equals(order.getSupplierId()))) {
                continue;
            }
            if (zero(item.getReceivedQty()).signum() > 0) {
                // 已收不齐的行若期间内有入库，已经在 judgeDelivery 里判过，不重复计
                continue;
            }
            SupplierPerformanceRow row = rows.computeIfAbsent(order.getSupplierId(), this::newRow);
            row.setOpenRows(row.getOpenRows() + 1);
        }
    }

    // ------------------------------------------------------------------ 价格偏差

    /** 基准价：订单行快照优先，其次协议表按入库日命中；都没有则返回 null（D6） */
    private AgreementBase agreementBase(Long supplierId, PurchaseReceiveItem item, PurchaseOrderItem orderItem,
                                        LocalDate receiveDate) {
        if (orderItem != null && orderItem.getAgreementPrice() != null
                && orderItem.getAgreementPrice().signum() > 0) {
            return new AgreementBase(orderItem.getAgreementPrice(), "AGREEMENT_SNAPSHOT");
        }
        PurchasePriceAgreement hit = agreementMapper.selectMatch(supplierId, item.getMaterialId(), receiveDate);
        if (hit != null && hit.getPrice() != null && hit.getPrice().signum() > 0) {
            return new AgreementBase(hit.getPrice(), "AGREEMENT_TABLE");
        }
        return null;
    }

    private SupplierDeviationRow deviationRow(PurchaseReceive head, PurchaseReceiveItem item,
                                              AgreementBase base, BigDecimal qty,
                                              Map<Long, BaseMaterial> materialMap) {
        SupplierDeviationRow r = new SupplierDeviationRow();
        r.setReceiveDocNo(head.getDocNo());
        BaseMaterial m = materialMap.get(item.getMaterialId());
        r.setMaterialCode(m == null ? null : m.getCode());
        r.setMaterialName(m == null ? null : m.getName());
        r.setReceiveDate(head.getReceiveDate());
        r.setQuantity(qty);
        r.setPrice(zero(item.getPrice()));
        r.setAgreementPrice(base.price);
        r.setDeviationRate(rate(r.getPrice(), base.price, 4));
        r.setBaseSource(base.source);
        return r;
    }

    private record AgreementBase(BigDecimal price, String source) {
    }

    // ------------------------------------------------------------------ 退货 / 名称 / 汇总

    private void fillReturns(Map<Long, SupplierPerformanceRow> rows, LocalDate start, LocalDate end, Long supplierId) {
        List<PurchaseReturn> returns = returnMapper.selectList(new LambdaQueryWrapper<PurchaseReturn>()
                .eq(PurchaseReturn::getStatus, "APPROVED")
                .between(PurchaseReturn::getReturnDate, start, end)
                .eq(supplierId != null, PurchaseReturn::getSupplierId, supplierId));
        for (PurchaseReturn r : returns) {
            SupplierPerformanceRow row = rows.computeIfAbsent(r.getSupplierId(), this::newRow);
            row.setReturnAmount(row.getReturnAmount().add(zero(r.getTotalAmount())));
        }
    }

    private void fillSupplierNames(List<SupplierPerformanceRow> rows) {
        List<Long> ids = rows.stream().map(SupplierPerformanceRow::getSupplierId)
                .filter(Objects::nonNull).distinct().collect(Collectors.toList());
        if (ids.isEmpty()) {
            return;
        }
        Map<Long, BaseSupplier> map = supplierMapper.selectBatchIds(ids).stream()
                .collect(Collectors.toMap(BaseSupplier::getId, Function.identity(), (a, b) -> a));
        rows.forEach(r -> {
            BaseSupplier s = map.get(r.getSupplierId());
            if (s != null) {
                r.setSupplierCode(s.getCode());
                r.setSupplierName(s.getName());
            }
        });
    }

    /** 评分（D8）：缺失维度按剩余权重归一，不当 0 分 */
    private void score(SupplierPerformanceRow r) {
        List<String> missing = new ArrayList<>();
        BigDecimal dScore = null;
        BigDecimal pScore = null;
        BigDecimal rScore = null;

        if (r.getDueRows() > 0) {
            dScore = ratio(r.getOnTimeRows(), r.getDueRows()).multiply(BigDecimal.valueOf(100));
            r.setOnTimeRate(ratio(r.getOnTimeRows(), r.getDueRows()).setScale(4, RoundingMode.HALF_UP));
        } else {
            missing.add("DELIVERY");
        }
        if (r.getComparedRows() > 0 && r.getBaseAmount().signum() > 0) {
            BigDecimal dev = rate(r.getActualAmount(), r.getBaseAmount(), 4);
            r.setDeviationRate(dev);
            // 贵 10% → 80 分；便宜不加分（cap 100）——低价低质不该被鼓励
            pScore = clamp100(BigDecimal.valueOf(100).subtract(dev.multiply(BigDecimal.valueOf(200))));
        } else {
            missing.add("PRICE");
        }
        if (r.getReceiptAmount().signum() > 0) {
            BigDecimal rr = share(r.getReturnAmount(), r.getReceiptAmount(), 4);
            r.setReturnRate(rr);
            // 退货率 2% → 90 分、10% → 50 分
            rScore = clamp100(BigDecimal.valueOf(100).subtract(rr.multiply(BigDecimal.valueOf(500))));
        } else {
            missing.add("RETURN");
        }
        r.setDeliveryScore(scale1(dScore));
        r.setPriceScore(scale1(pScore));
        r.setReturnScore(scale1(rScore));

        BigDecimal weightSum = BigDecimal.ZERO;
        BigDecimal weighted = BigDecimal.ZERO;
        if (dScore != null) {
            weightSum = weightSum.add(W_DELIVERY);
            weighted = weighted.add(dScore.multiply(W_DELIVERY));
        }
        if (pScore != null) {
            weightSum = weightSum.add(W_PRICE);
            weighted = weighted.add(pScore.multiply(W_PRICE));
        }
        if (rScore != null) {
            weightSum = weightSum.add(W_RETURN);
            weighted = weighted.add(rScore.multiply(W_RETURN));
        }
        if (weightSum.signum() > 0) {
            BigDecimal total = weighted.divide(weightSum, 1, RoundingMode.HALF_UP);
            r.setTotalScore(total);
            r.setGrade(grade(total));
        }
        r.setMissingDims(missing);
        int validRows = Math.max(r.getDueRows(), r.getComparedRows());
        r.setSampleWarning(validRows < SAMPLE_THRESHOLD);
    }

    private static String grade(BigDecimal total) {
        if (total.compareTo(BigDecimal.valueOf(90)) >= 0) return "A";
        if (total.compareTo(BigDecimal.valueOf(80)) >= 0) return "B";
        if (total.compareTo(BigDecimal.valueOf(70)) >= 0) return "C";
        return "D";
    }

    /** 下钻明细要显示物料编码与名称：列表页不查物料，抽屉里只给 id 用户认不出（坑 58） */
    private static void fillMaterial(SupplierLateRow r, BaseMaterial m) {
        r.setMaterialCode(m == null ? null : m.getCode());
        r.setMaterialName(m == null ? null : m.getName());
    }

    private Map<Long, BaseMaterial> materialMap(List<PurchaseReceiveItem> items,
                                                Map<Long, PurchaseOrderItem> orderItemMap) {
        Set<Long> ids = new LinkedHashSet<>();
        items.forEach(i -> {
            if (i.getMaterialId() != null) {
                ids.add(i.getMaterialId());
            }
        });
        orderItemMap.values().forEach(i -> {
            if (i.getMaterialId() != null) {
                ids.add(i.getMaterialId());
            }
        });
        if (ids.isEmpty()) {
            return Map.of();
        }
        return materialMapper.selectBatchIds(ids).stream()
                .collect(Collectors.toMap(BaseMaterial::getId, Function.identity(), (a, b) -> a));
    }

    private SupplierPerformanceResponse fillSummary(SupplierPerformanceResponse resp) {
        List<SupplierPerformanceRow> rows = resp.getRows();
        resp.setSupplierCount(rows.size());
        resp.setTotalReceiptAmount(rows.stream().map(SupplierPerformanceRow::getReceiptAmount)
                .reduce(BigDecimal.ZERO, BigDecimal::add));
        resp.setTotalReturnAmount(rows.stream().map(SupplierPerformanceRow::getReturnAmount)
                .reduce(BigDecimal.ZERO, BigDecimal::add));
        int due = rows.stream().mapToInt(SupplierPerformanceRow::getDueRows).sum();
        int onTime = rows.stream().mapToInt(SupplierPerformanceRow::getOnTimeRows).sum();
        resp.setTotalNoDueRows(rows.stream().mapToInt(SupplierPerformanceRow::getNoDueRows).sum());
        resp.setTotalOpenRows(rows.stream().mapToInt(SupplierPerformanceRow::getOpenRows).sum());
        resp.setSampleWarningCount((int) rows.stream().filter(r -> Boolean.TRUE.equals(r.getSampleWarning())).count());
        if (due > 0) {
            resp.setOverallOnTimeRate(ratio(onTime, due).setScale(4, RoundingMode.HALF_UP));
        }
        if (resp.getTotalReceiptAmount().signum() > 0) {
            resp.setOverallReturnRate(share(resp.getTotalReturnAmount(), resp.getTotalReceiptAmount(), 4));
        }
        return resp;
    }

    // ------------------------------------------------------------------ 工具

    private SupplierPerformanceRow newRow(Long supplierId) {
        SupplierPerformanceRow r = new SupplierPerformanceRow();
        r.setSupplierId(supplierId);
        r.setDueRows(0);
        r.setOnTimeRows(0);
        r.setLateRows(0);
        r.setNoDueRows(0);
        r.setOpenRows(0);
        r.setPartialLateRows(0);
        r.setComparedRows(0);
        r.setNoAgreementRows(0);
        r.setReceiptAmount(BigDecimal.ZERO);
        r.setReturnAmount(BigDecimal.ZERO);
        r.setActualAmount(BigDecimal.ZERO);
        r.setBaseAmount(BigDecimal.ZERO);
        return r;
    }

    private Map<Long, String> orderDocNos(Map<Long, PurchaseOrderItem> orderItems) {
        List<Long> orderIds = orderItems.values().stream().map(PurchaseOrderItem::getOrderId)
                .filter(Objects::nonNull).distinct().collect(Collectors.toList());
        if (orderIds.isEmpty()) {
            return Map.of();
        }
        return orderMapper.selectBatchIds(orderIds).stream()
                .filter(o -> o.getDocNo() != null)
                .collect(Collectors.toMap(PurchaseOrder::getId, PurchaseOrder::getDocNo, (a, b) -> a));
    }

    /** 首次入库日：查「这些订单行的全部入库行」（不限期间），只认已过账入库单 */
    private Map<Long, LocalDate> firstReceiveDates(List<Long> orderItemIds) {
        if (orderItemIds.isEmpty()) {
            return Map.of();
        }
        List<PurchaseReceiveItem> all = receiveItemMapper.selectList(new LambdaQueryWrapper<PurchaseReceiveItem>()
                .in(PurchaseReceiveItem::getOrderItemId, orderItemIds));
        List<Long> headIds = all.stream().map(PurchaseReceiveItem::getReceiveId).distinct().collect(Collectors.toList());
        if (headIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, LocalDate> dateMap = receiveMapper.selectBatchIds(headIds).stream()
                .filter(h -> "APPROVED".equals(h.getStatus()) && h.getReceiveDate() != null)
                .collect(Collectors.toMap(PurchaseReceive::getId, PurchaseReceive::getReceiveDate, (a, b) -> a));
        Map<Long, LocalDate> result = new HashMap<>();
        for (PurchaseReceiveItem item : all) {
            LocalDate day = dateMap.get(item.getReceiveId());
            if (day == null || item.getOrderItemId() == null) {
                continue;
            }
            result.merge(item.getOrderItemId(), day, (a, b) -> a.isBefore(b) ? a : b);
        }
        return result;
    }

    private List<SupplierLateRow> topLate(List<SupplierLateRow> list) {
        if (list == null) return new ArrayList<>();
        return list.stream().sorted(Comparator.comparing(SupplierLateRow::getDaysLate,
                Comparator.nullsLast(Comparator.reverseOrder())))
                .limit(DETAIL_LIMIT).collect(Collectors.toList());
    }

    private List<SupplierDeviationRow> topDeviation(List<SupplierDeviationRow> list) {
        if (list == null) return new ArrayList<>();
        return list.stream().sorted(Comparator.comparing((SupplierDeviationRow d) -> d.getDeviationRate().abs()).reversed())
                .limit(DETAIL_LIMIT).collect(Collectors.toList());
    }

    private static BigDecimal zero(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static BigDecimal ratio(int a, int b) {
        return b == 0 ? BigDecimal.ZERO : BigDecimal.valueOf(a).divide(BigDecimal.valueOf(b), 4, RoundingMode.HALF_UP);
    }

    /** part / total，保留 scale 位——比率不是「相对偏差」，别拿 {@link #rate} 直接套（会算出 1−比率） */
    private static BigDecimal share(BigDecimal part, BigDecimal total, int scale) {
        if (total == null || total.signum() == 0) {
            return BigDecimal.ZERO;
        }
        return part.divide(total, scale, RoundingMode.HALF_UP);
    }

    /** (actual / base) − 1，保留 scale 位 */
    private static BigDecimal rate(BigDecimal actual, BigDecimal base, int scale) {
        if (base == null || base.signum() == 0) {
            return BigDecimal.ZERO;
        }
        return actual.divide(base, scale + 2, RoundingMode.HALF_UP)
                .subtract(BigDecimal.ONE).setScale(scale, RoundingMode.HALF_UP);
    }

    private static BigDecimal clamp100(BigDecimal v) {
        if (v.compareTo(BigDecimal.ZERO) < 0) return BigDecimal.ZERO;
        if (v.compareTo(BigDecimal.valueOf(100)) > 0) return BigDecimal.valueOf(100);
        return v;
    }

    private static BigDecimal scale1(BigDecimal v) {
        return v == null ? null : v.setScale(1, RoundingMode.HALF_UP);
    }
}
