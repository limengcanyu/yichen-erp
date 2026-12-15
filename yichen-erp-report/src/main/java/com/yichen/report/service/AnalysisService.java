package com.yichen.report.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.entity.FinPayable;
import com.yichen.finance.entity.FinReceivable;
import com.yichen.finance.mapper.FinPayableMapper;
import com.yichen.finance.mapper.FinReceivableMapper;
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

    private final FinReceivableMapper receivableMapper;
    private final FinPayableMapper payableMapper;
    private final BaseCustomerMapper customerMapper;
    private final BaseSupplierMapper supplierMapper;
    private final BaseMaterialMapper materialMapper;
    private final PurchaseReceiveMapper receiveMapper;
    private final PurchaseReceiveItemMapper receiveItemMapper;
    private final InvTransactionMapper transactionMapper;
    private final InvStockMapper stockMapper;
    private final StockDailyService stockDailyService;

    // ---------------- 账龄 ----------------

    public AgingResponse aging(String type, LocalDate asOf) {
        String t = StringUtils.hasText(type) ? type.trim().toUpperCase() : "AR";
        if (!"AR".equals(t) && !"AP".equals(t)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "账龄类型只能是 AR 或 AP");
        }
        LocalDate date = asOf == null ? LocalDate.now() : asOf;
        AgingResponse resp = new AgingResponse();
        resp.setType(t);
        resp.setAsOf(date);
        Map<Long, AgingRow> rows = new LinkedHashMap<>();

        if ("AR".equals(t)) {
            List<FinReceivable> list = receivableMapper.selectList(new LambdaQueryWrapper<FinReceivable>()
                    .in(FinReceivable::getStatus, "OPEN", "PARTIAL"));
            Map<Long, String> names = customerNames(list.stream()
                    .map(FinReceivable::getCustomerId).filter(Objects::nonNull).distinct().toList());
            for (FinReceivable ar : list) {
                BigDecimal remaining = zero(ar.getAmount()).subtract(zero(ar.getSettledAmount()));
                if (remaining.signum() <= 0) continue;
                AgingRow row = rows.computeIfAbsent(ar.getCustomerId(), id -> newRow(id, names));
                addBucket(resp, row, remaining, ar.getDueDate(), date);
            }
        } else {
            List<FinPayable> list = payableMapper.selectList(new LambdaQueryWrapper<FinPayable>()
                    .in(FinPayable::getStatus, "OPEN", "PARTIAL"));
            Map<Long, String> names = supplierNames(list.stream()
                    .map(FinPayable::getSupplierId).filter(Objects::nonNull).distinct().toList());
            for (FinPayable ap : list) {
                BigDecimal remaining = zero(ap.getAmount()).subtract(zero(ap.getSettledAmount()));
                if (remaining.signum() <= 0) continue;
                AgingRow row = rows.computeIfAbsent(ap.getSupplierId(), id -> newRow(id, names));
                addBucket(resp, row, remaining, ap.getDueDate(), date);
            }
        }

        List<AgingRow> sorted = new ArrayList<>(rows.values());
        sorted.sort(Comparator.comparing(AgingRow::getTotal).reversed());
        resp.setRows(sorted);
        return resp;
    }

    private AgingRow newRow(Long partnerId, Map<Long, String> names) {
        AgingRow row = new AgingRow();
        row.setPartnerId(partnerId);
        row.setPartnerName(names.getOrDefault(partnerId, "未知往来单位"));
        row.setTotal(BigDecimal.ZERO);
        row.setNotDue(BigDecimal.ZERO);
        row.setD1To30(BigDecimal.ZERO);
        row.setD31To60(BigDecimal.ZERO);
        row.setD61To90(BigDecimal.ZERO);
        row.setOver90(BigDecimal.ZERO);
        return row;
    }

    private void addBucket(AgingResponse resp, AgingRow row, BigDecimal amount,
                           LocalDate dueDate, LocalDate asOf) {
        row.setTotal(row.getTotal().add(amount));
        row.setInvoiceCount(row.getInvoiceCount() + 1);
        resp.setTotal(resp.getTotal().add(amount));
        resp.setInvoiceCount(resp.getInvoiceCount() + 1);
        if (dueDate == null) {
            row.setNotDue(row.getNotDue().add(amount));
            resp.setNotDue(resp.getNotDue().add(amount));
            return;
        }
        long overdue = ChronoUnit.DAYS.between(dueDate, asOf);
        if (overdue <= 0) {
            row.setNotDue(row.getNotDue().add(amount));
            resp.setNotDue(resp.getNotDue().add(amount));
        } else if (overdue <= 30) {
            row.setD1To30(row.getD1To30().add(amount));
            resp.setD1To30(resp.getD1To30().add(amount));
        } else if (overdue <= 60) {
            row.setD31To60(row.getD31To60().add(amount));
            resp.setD31To60(resp.getD31To60().add(amount));
        } else if (overdue <= 90) {
            row.setD61To90(row.getD61To90().add(amount));
            resp.setD61To90(resp.getD61To90().add(amount));
        } else {
            row.setOver90(row.getOver90().add(amount));
            resp.setOver90(resp.getOver90().add(amount));
        }
    }

    private Map<Long, String> customerNames(List<Long> ids) {
        if (ids.isEmpty()) return Map.of();
        return customerMapper.selectBatchIds(ids).stream()
                .collect(Collectors.toMap(BaseCustomer::getId, BaseCustomer::getName, (a, b) -> a));
    }

    private Map<Long, String> supplierNames(List<Long> ids) {
        if (ids.isEmpty()) return Map.of();
        return supplierMapper.selectBatchIds(ids).stream()
                .collect(Collectors.toMap(BaseSupplier::getId, BaseSupplier::getName, (a, b) -> a));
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
