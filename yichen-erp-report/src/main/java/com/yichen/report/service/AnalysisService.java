package com.yichen.report.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.AgingDetailRow;
import com.yichen.finance.dto.AgingSalesmanSummary;
import com.yichen.finance.dto.AgingSummary;
import com.yichen.finance.service.AgingService;
import com.yichen.inventory.entity.InvStock;
import com.yichen.inventory.entity.InvTransaction;
import com.yichen.inventory.mapper.InvStockMapper;
import com.yichen.inventory.mapper.InvTransactionMapper;
import com.yichen.inventory.entity.InvStockDaily;
import com.yichen.inventory.service.StockDailyService;
import com.yichen.purchase.entity.PurchaseReceive;
import com.yichen.purchase.entity.PurchaseReceiveItem;
import com.yichen.purchase.mapper.PurchaseReceiveItemMapper;
import com.yichen.purchase.mapper.PurchaseReceiveMapper;
import com.yichen.report.dto.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 经营分析：应收/应付账龄、采购价格趋势、库存周转。
 * 所有报表基于现有业务表实时汇总，不额外落汇总表。
 */
@Service
@RequiredArgsConstructor
public class AnalysisService {

    private static final DateTimeFormatter MONTH_FMT = DateTimeFormatter.ofPattern("yyyy-MM");

    private final BaseMaterialMapper materialMapper;
    private final PurchaseReceiveMapper receiveMapper;
    private final PurchaseReceiveItemMapper receiveItemMapper;
    private final InvTransactionMapper transactionMapper;
    private final InvStockMapper stockMapper;
    private final StockDailyService stockDailyService;
    private final AgingService agingService;

    // ---------------- 账龄（实现在 finance.AgingService，这里只做入口） ----------------

    public AgingSummary aging(String type, LocalDate asOf, String basis, Long partnerId,
                              String keyword, BigDecimal minOutstanding, Boolean onlyOverdue) {
        return agingService.summary(type, asOf, basis, partnerId, keyword, minOutstanding, onlyOverdue);
    }

    public List<AgingDetailRow> agingDetail(String type, Long partnerId, LocalDate asOf, String basis) {
        return agingService.detail(type, partnerId, asOf, basis);
    }

    /** 按业务员的应收账龄（M84）。只支持应收——应付没有「采购员」主数据。 */
    public AgingSalesmanSummary agingBySalesman(LocalDate asOf, String basis, String keyword,
                                                BigDecimal minOutstanding, Boolean onlyOverdue) {
        return agingService.bySalesman(asOf, basis, keyword, minOutstanding, onlyOverdue);
    }

    // ---------------- 采购价格趋势 ----------------

    public PriceTrendResponse purchasePrice(Long materialId, LocalDate from, LocalDate to) {
        if (materialId == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请选择物料");
        }
        LocalDate end = to == null ? LocalDate.now() : to;
        LocalDate start = from == null ? end.minusMonths(6) : from;
        if (start.isAfter(end)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "开始日期不能晚于结束日期");
        }
        BaseMaterial material = materialMapper.selectById(materialId);
        if (material == null) throw new BusinessException(ErrorCode.NOT_FOUND, "物料不存在");

        PriceTrendResponse resp = new PriceTrendResponse();
        resp.setMaterialId(materialId);
        resp.setMaterialCode(material.getCode());
        resp.setMaterialName(material.getName());
        resp.setUnit(material.getUnit());
        resp.setFrom(start);
        resp.setTo(end);

        List<PurchaseReceive> receives = receiveMapper.selectList(new LambdaQueryWrapper<PurchaseReceive>()
                .eq(PurchaseReceive::getStatus, "APPROVED")
                .between(PurchaseReceive::getReceiveDate, start, end));
        if (receives.isEmpty()) return resp;
        Map<Long, PurchaseReceive> receiveMap = receives.stream()
                .collect(Collectors.toMap(PurchaseReceive::getId, Function.identity(), (a, b) -> a));
        List<Long> ids = new ArrayList<>(receiveMap.keySet());
        List<PurchaseReceiveItem> items = receiveItemMapper.selectList(new LambdaQueryWrapper<PurchaseReceiveItem>()
                .in(PurchaseReceiveItem::getReceiveId, ids)
                .eq(PurchaseReceiveItem::getMaterialId, materialId));

        Map<YearMonth, PriceAccumulator> accMap = new TreeMap<>();
        BigDecimal totalQty = BigDecimal.ZERO;
        BigDecimal totalAmount = BigDecimal.ZERO;
        for (PurchaseReceiveItem item : items) {
            PurchaseReceive head = receiveMap.get(item.getReceiveId());
            if (head == null || head.getReceiveDate() == null) continue;
            YearMonth ym = YearMonth.from(head.getReceiveDate());
            PriceAccumulator acc = accMap.computeIfAbsent(ym, k -> new PriceAccumulator());
            BigDecimal qty = zero(item.getQuantity());
            BigDecimal amount = item.getAmount() == null
                    ? qty.multiply(zero(item.getPrice())) : zero(item.getAmount());
            BigDecimal price = zero(item.getPrice());
            acc.quantity = acc.quantity.add(qty);
            acc.amount = acc.amount.add(amount);
            acc.minPrice = acc.minPrice == null ? price : acc.minPrice.min(price);
            acc.maxPrice = acc.maxPrice == null ? price : acc.maxPrice.max(price);
            acc.receiveIds.add(item.getReceiveId());
            totalQty = totalQty.add(qty);
            totalAmount = totalAmount.add(amount);
        }
        List<PriceTrendPoint> points = new ArrayList<>();
        for (Map.Entry<YearMonth, PriceAccumulator> e : accMap.entrySet()) {
            PriceAccumulator acc = e.getValue();
            PriceTrendPoint p = new PriceTrendPoint();
            p.setMonth(e.getKey().format(MONTH_FMT));
            p.setQuantity(acc.quantity);
            p.setAmount(acc.amount.setScale(4, RoundingMode.HALF_UP));
            p.setAvgPrice(divide(acc.amount, acc.quantity, 4));
            p.setMinPrice(acc.minPrice == null ? BigDecimal.ZERO : acc.minPrice);
            p.setMaxPrice(acc.maxPrice == null ? BigDecimal.ZERO : acc.maxPrice);
            p.setReceiveCount(acc.receiveIds.size());
            points.add(p);
        }
        resp.setPoints(points);
        resp.setTotalQuantity(totalQty);
        resp.setTotalAmount(totalAmount.setScale(4, RoundingMode.HALF_UP));
        resp.setAvgPrice(divide(totalAmount, totalQty, 4));
        return resp;
    }

    private static class PriceAccumulator {
        BigDecimal quantity = BigDecimal.ZERO;
        BigDecimal amount = BigDecimal.ZERO;
        BigDecimal minPrice;
        BigDecimal maxPrice;
        Set<Long> receiveIds = new HashSet<>();
    }

    // ---------------- 库存周转 ----------------

    public TurnoverResponse turnover(LocalDate from, LocalDate to) {
        LocalDate end = to == null ? LocalDate.now() : to;
        LocalDate start = from == null ? end.minusDays(89) : from;
        if (start.isAfter(end)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "开始日期不能晚于结束日期");
        }
        long periodDays = Math.max(1, ChronoUnit.DAYS.between(start, end) + 1);

        // 先用流水回补区间历史快照（幂等，不覆盖变动时写入的精确值），让首次查询也有真实快照可用
        int backfilled = stockDailyService.backfill(start, end);
        Map<Long, List<InvStockDaily>> snapshots = stockDailyService.snapshots(start, end);

        List<InvTransaction> txs = transactionMapper.selectList(new LambdaQueryWrapper<InvTransaction>()
                .eq(InvTransaction::getTransType, "SALE_OUT")
                .ge(InvTransaction::getTransTime, start.atStartOfDay())
                .lt(InvTransaction::getTransTime, end.plusDays(1).atStartOfDay()));
        Map<Long, QtyCost> outbound = new LinkedHashMap<>();
        for (InvTransaction tx : txs) {
            QtyCost c = outbound.computeIfAbsent(tx.getMaterialId(), id -> new QtyCost());
            c.qty = c.qty.add(zero(tx.getQuantity()).abs());
            c.cost = c.cost.add(zero(tx.getCostAmount()));
        }

        List<InvStock> stocks = stockMapper.selectList(new LambdaQueryWrapper<>());
        Map<Long, QtyCost> stockMap = new LinkedHashMap<>();
        for (InvStock s : stocks) {
            QtyCost c = stockMap.computeIfAbsent(s.getMaterialId(), id -> new QtyCost());
            BigDecimal qty = zero(s.getQuantity());
            c.qty = c.qty.add(qty);
            c.cost = c.cost.add(qty.multiply(zero(s.getCostPrice())));
        }

        Set<Long> materialIds = new LinkedHashSet<>();
        materialIds.addAll(outbound.keySet());
        materialIds.addAll(stockMap.keySet());
        Map<Long, BaseMaterial> materials = materialIds.isEmpty() ? Map.of()
                : materialMapper.selectBatchIds(materialIds).stream()
                .collect(Collectors.toMap(BaseMaterial::getId, Function.identity(), (a, b) -> a));

        TurnoverResponse resp = new TurnoverResponse();
        resp.setFrom(start);
        resp.setTo(end);
        resp.setPeriodDays(periodDays);
        resp.setBackfilled(backfilled);
        List<TurnoverRow> rows = new ArrayList<>();
        long slow = 0;
        long snapshotMaterials = 0;
        for (Long id : materialIds) {
            QtyCost out = outbound.getOrDefault(id, new QtyCost());
            QtyCost stock = stockMap.getOrDefault(id, new QtyCost());
            if (out.qty.signum() == 0 && stock.qty.signum() == 0) continue;
            BaseMaterial m = materials.get(id);
            TurnoverRow row = new TurnoverRow();
            row.setMaterialId(id);
            row.setMaterialCode(m == null ? "N/A" : m.getCode());
            row.setMaterialName(m == null ? "已删除物料" : m.getName());
            row.setUnit(m == null ? null : m.getUnit());
            row.setOutboundQty(out.qty);
            row.setOutboundCost(out.cost.setScale(4, RoundingMode.HALF_UP));
            row.setStockQty(stock.qty);
            row.setStockValue(stock.cost.setScale(4, RoundingMode.HALF_UP));

            // 标准口径：区间内每日快照的均值做分母；没有快照则回退到当前库存金额
            BigDecimal avg = averageStockValue(snapshots.get(id), start, end, periodDays);
            boolean snapBased = avg != null;
            if (!snapBased) avg = stock.cost; // 回退：保持与原"当前库存近似"口径一致
            row.setSnapshotBased(snapBased);
            BigDecimal avgScaled = avg.setScale(4, RoundingMode.HALF_UP);
            row.setAvgStockValue(avgScaled);
            if (snapBased) snapshotMaterials++;

            if (avg.signum() > 0) {
                BigDecimal rate = out.cost.divide(avg, 4, RoundingMode.HALF_UP);
                row.setTurnoverRate(rate);
                if (rate.signum() > 0) {
                    row.setTurnoverDays(BigDecimal.valueOf(periodDays)
                            .divide(rate, 1, RoundingMode.HALF_UP));
                }
                if (rate.compareTo(BigDecimal.ONE) < 0) slow++;
            } else if (out.cost.signum() > 0) {
                slow++;
            }
            rows.add(row);
        }
        rows.sort(Comparator.comparing(TurnoverRow::getOutboundCost).reversed()
                .thenComparing(Comparator.comparing(TurnoverRow::getAvgStockValue).reversed()));
        resp.setRows(rows);
        resp.setMaterialCount(rows.size());
        resp.setSlowMovingCount(slow);
        resp.setSnapshotMaterialCount(snapshotMaterials);
        resp.setTotalOutboundCost(rows.stream().map(TurnoverRow::getOutboundCost)
                .reduce(BigDecimal.ZERO, BigDecimal::add));
        resp.setTotalStockValue(rows.stream().map(TurnoverRow::getStockValue)
                .reduce(BigDecimal.ZERO, BigDecimal::add));
        resp.setTotalAvgStockValue(rows.stream().map(TurnoverRow::getAvgStockValue)
                .reduce(BigDecimal.ZERO, BigDecimal::add));
        return resp;
    }

    /**
     * 按日结快照求区间平均库存金额：对区间内每一天做前向填充（取不晚于该日的最近快照值），
     * 再按天数求平均。快照只覆盖有库存变动的日期，非变动日沿用前一结存。
     * @return null 表示该物料在区间内没有任何快照（调用方回退到当前库存）
     */
    private BigDecimal averageStockValue(List<InvStockDaily> rows, LocalDate from, LocalDate to, long periodDays) {
        if (rows == null || rows.isEmpty()) return null;
        BigDecimal sum = BigDecimal.ZERO;
        int counted = 0;
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            BigDecimal v = StockDailyService.valueAt(rows, d);
            if (v == null) continue; // 区间开始前也无快照，该日不计入
            sum = sum.add(v);
            counted++;
        }
        if (counted == 0) return null;
        return sum.divide(BigDecimal.valueOf(counted), 4, RoundingMode.HALF_UP);
    }

    private static class QtyCost {
        BigDecimal qty = BigDecimal.ZERO;
        BigDecimal cost = BigDecimal.ZERO;
    }

    private BigDecimal divide(BigDecimal a, BigDecimal b, int scale) {
        if (a == null || b == null || b.signum() == 0) return BigDecimal.ZERO;
        return a.divide(b, scale, RoundingMode.HALF_UP);
    }

    private BigDecimal zero(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }
}
