package com.yichen.inventory.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.inventory.entity.InvStock;
import com.yichen.inventory.entity.InvStockDaily;
import com.yichen.inventory.entity.InvStockDailyWh;
import com.yichen.inventory.entity.InvTransaction;
import com.yichen.inventory.mapper.InvStockDailyMapper;
import com.yichen.inventory.mapper.InvStockDailyWhMapper;
import com.yichen.inventory.mapper.InvStockMapper;
import com.yichen.inventory.mapper.InvTransactionMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 库存日结快照服务：
 * - 库存变动后在调用方事务内捕获当天精确结存（跨仓汇总）
 * - 历史区间按流水回补（幂等，只写有变动的日期 + 区间期初）
 * - 报表对非变动日采用"前向填充"：取不晚于该日的最近一条快照
 *
 * 快照是统计表，不参与业务状态；生成失败不应影响库存业务，故回补/捕获对外吞异常。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StockDailyService {

    private final InvStockMapper stockMapper;
    private final InvStockDailyMapper dailyMapper;
    private final InvStockDailyWhMapper dailyWhMapper;
    private final InvTransactionMapper transactionMapper;

    /** 库存变动后调用（在调用方事务内），把该物料当天结存刷新为最新值（物料级 + 仓库级双写） */
    @Transactional(rollbackFor = Exception.class)
    public void capture(LocalDate date, Long materialId) {
        try {
            List<InvStock> stocks = stockMapper.selectList(new LambdaQueryWrapper<InvStock>()
                    .eq(InvStock::getMaterialId, materialId));
            BigDecimal[] totals = totalsOf(stocks);
            upsert(materialId, date, totals[0], totals[1], totals[2], totals[3], true);
            // M113：仓级双写。判据是「该桶有台账行」而不是「数量非 0」——出清当天必须留一行 0，
            // 否则读侧前向填充会把出清前的旧结存一直延续下去（报表显示还压着货，实际早发完了）。
            for (Map.Entry<Long, BigDecimal[]> e : byWarehouse(stocks).entrySet()) {
                BigDecimal[] v = e.getValue();
                upsertWh(e.getKey(), materialId, date, v[0], v[1], v[2], v[3], true);
            }
        } catch (Exception e) {
            log.warn("库存日结快照捕获失败 material={} date={}: {}", materialId, date, e.getMessage());
        }
    }

    /**
     * 按流水回补 [from, to] 的历史快照。幂等：已存在的 (物料, 日期) 不覆盖，
     * 避免抹掉变动时写入的精确值。返回本次新增快照条数。
     */
    @Transactional(rollbackFor = Exception.class)
    /**
     * 删除指定物料在 {@code date} 这天的快照（{@code keep} 等于该天时不动）。
     *
     * <p>M54 库存期初用：{@code InventoryService.doIncrease} 内部会 {@code capture(now())}，
     * 期初落库时会顺手写下一条「今天」的快照。期初单是把历史搬到现在，不该在快照表里
     * 留下「今天」这个假日期，否则日结历史会显示「期初日一条 + 今天一条、中间全空」。
     * 安全性由 {@code StockOpeningService} 的重建守卫保证：期初日之后没有任何业务流水。
     */
    public int clearSnapshots(LocalDate date, java.util.Collection<Long> materialIds, LocalDate keep) {
        if (date == null || materialIds == null || materialIds.isEmpty() || date.equals(keep)) {
            return 0;
        }
        int removed = dailyMapper.delete(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<InvStockDaily>()
                .eq(InvStockDaily::getStatDate, date)
                .in(InvStockDaily::getMaterialId, materialIds));
        // M113：仓级必须同步清，否则期初重建后仓级会残留「今天」的假行
        dailyWhMapper.delete(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<InvStockDailyWh>()
                .eq(InvStockDailyWh::getStatDate, date)
                .in(InvStockDailyWh::getMaterialId, materialIds));
        return removed;
    }

    public int backfill(LocalDate from, LocalDate to) {
        int inserted = 0;
        int insertedWh = 0;
        try {
            LocalDateTime endExclusive = to.plusDays(1).atStartOfDay();
            // 只取区间末之前的流水：期初结存由更早的流水累加得到
            List<InvTransaction> txs = transactionMapper.selectList(
                    new LambdaQueryWrapper<InvTransaction>()
                            .le(InvTransaction::getCreatedTime, endExclusive.minusNanos(1))
                            .orderByAsc(InvTransaction::getCreatedTime)
                            .orderByAsc(InvTransaction::getId));
            Map<Long, List<InvTransaction>> byMaterial = new LinkedHashMap<>();
            for (InvTransaction tx : txs) {
                if (tx.getMaterialId() == null) continue;
                byMaterial.computeIfAbsent(tx.getMaterialId(), k -> new ArrayList<>()).add(tx);
            }
            // 另一个来源：当前有库存但可能没有流水的物料（历史导入数据）
            for (InvStock s : stockMapper.selectList(new LambdaQueryWrapper<InvStock>()
                    .gt(InvStock::getQuantity, BigDecimal.ZERO))) {
                byMaterial.computeIfAbsent(s.getMaterialId(), k -> new ArrayList<>());
            }

            for (Map.Entry<Long, List<InvTransaction>> e : byMaterial.entrySet()) {
                Long materialId = e.getKey();
                List<InvTransaction> list = e.getValue();
                list.sort(Comparator.comparing(InvTransaction::getCreatedTime,
                        Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(InvTransaction::getId, Comparator.nullsLast(Comparator.naturalOrder())));

                BigDecimal qty = BigDecimal.ZERO;
                BigDecimal qc = BigDecimal.ZERO;
                BigDecimal blocked = BigDecimal.ZERO;
                BigDecimal value = BigDecimal.ZERO;
                // M113：同一遍回放的累加结果再按仓维护一份。不新开第二遍回放——
                // 两遍必然出现两套排序/两套符号规则，Σ仓 == 物料级就只剩下"靠纪律"。
                Map<Long, BigDecimal[]> whAcc = new LinkedHashMap<>();
                for (InvTransaction tx : list) {
                    LocalDateTime t = tx.getCreatedTime();
                    if (t == null) continue;
                    LocalDate d = t.toLocalDate();
                    BigDecimal q = nz(tx.getQuantity());
                    BigDecimal c = nz(tx.getCostAmount());
                    BigDecimal signed = q.signum() < 0 ? c.negate() : c;
                    // 数量按库存状态分别累加；金额按符号扣减（出库为负、入库/盘盈为正），三状态共同承担成本
                    switch (statusOf(tx)) {
                        case "QC" -> qc = qc.add(q);
                        case "BLOCKED" -> blocked = blocked.add(q);
                        default -> qty = qty.add(q);
                    }
                    value = value.add(signed);
                    Long wh = tx.getWarehouseId() == null ? 0L : tx.getWarehouseId();
                    BigDecimal[] acc = whAcc.computeIfAbsent(wh, k -> new BigDecimal[]{
                            BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO});
                    switch (statusOf(tx)) {
                        case "QC" -> acc[1] = acc[1].add(q);
                        case "BLOCKED" -> acc[2] = acc[2].add(q);
                        default -> acc[0] = acc[0].add(q);
                    }
                    acc[3] = acc[3].add(signed);
                    if (!d.isBefore(from) && !d.isAfter(to)) {
                        // 仓级与物料级必须同源同判定：物料级本次没写进去（该日已有 capture 写的真值），
                        // 仓级也不能写回放值。否则同一天出现「物料级 = 当时的台账快照、仓级 = 事后回放推算」
                        // 两套数字（真机 2026-12 有 29 行对不上，仓级出现 -9 的负库存）。
                        boolean fresh = upsert(materialId, d, qty, qc, blocked, value, false);
                        if (fresh) {
                            inserted++;
                            for (Map.Entry<Long, BigDecimal[]> we : whAcc.entrySet()) {
                                BigDecimal[] v = we.getValue();
                                if (upsertWh(we.getKey(), materialId, d, v[0], v[1], v[2], v[3], false)) {
                                    insertedWh++;
                                }
                            }
                        }
                    }
                }
                // 区间期初：若区间首日之前无快照，补一条"截至首日前"的结存，供前向填充取初值
                if (!txs.isEmpty()) {
                    BigDecimal[] init = initialBalances(list, from);
                    if (upsert(materialId, from, init[0], init[1], init[2], init[3], false)) {
                        inserted++;
                        // 期初只有物料级合计、没有仓分布（回放不保留「首日之前的仓余额」），
                        // 记作「未指定仓」，保证 Σ仓 == 物料级；否则报表前向填充在这一天会凭空掉到 0。
                        if (upsertWh(0L, materialId, from, init[0], init[1], init[2], init[3], false)) {
                            insertedWh++;
                        }
                    }
                }
            }
        } catch (Exception ex) {
            log.warn("库存日结快照回补失败 from={} to={}: {}", from, to, ex.getMessage());
        }
        if (insertedWh > 0) {
            log.debug("库存日结快照回补（仓库维度）from={} to={} 新增 {} 行", from, to, insertedWh);
        }
        return inserted;
    }

    /** 截至 from 当天零点前的结存：[非限制, 质检, 冻结, 金额] */
    private BigDecimal[] initialBalances(List<InvTransaction> list, LocalDate from) {
        BigDecimal qty = BigDecimal.ZERO;
        BigDecimal qc = BigDecimal.ZERO;
        BigDecimal blocked = BigDecimal.ZERO;
        BigDecimal value = BigDecimal.ZERO;
        for (InvTransaction tx : list) {
            LocalDateTime t = tx.getCreatedTime();
            if (t == null || !t.toLocalDate().isBefore(from)) break;
            BigDecimal q = nz(tx.getQuantity());
            BigDecimal c = nz(tx.getCostAmount());
            switch (statusOf(tx)) {
                case "QC" -> qc = qc.add(q);
                case "BLOCKED" -> blocked = blocked.add(q);
                default -> qty = qty.add(q);
            }
            value = value.add(q.signum() < 0 ? c.negate() : c);
        }
        return new BigDecimal[]{qty, qc, blocked, value};
    }

    /** 老流水没有 stock_status（默认 UNRESTRICTED），空值一律按非限制处理 */
    private static String statusOf(InvTransaction tx) {
        return tx.getStockStatus() == null || tx.getStockStatus().isBlank()
                ? InventoryService.STATUS_UNRESTRICTED : tx.getStockStatus();
    }

    /** 读某物料当前跨仓结存：[非限制, 质检, 冻结, 金额]，金额按三状态总量计价 */
    private BigDecimal[] totalsOf(List<InvStock> stocks) {
        BigDecimal qty = BigDecimal.ZERO;
        BigDecimal qc = BigDecimal.ZERO;
        BigDecimal blocked = BigDecimal.ZERO;
        BigDecimal value = BigDecimal.ZERO;
        for (InvStock s : stocks) {
            BigDecimal q = nz(s.getQuantity());
            BigDecimal qcQ = nz(s.getQcQty());
            BigDecimal blQ = nz(s.getBlockedQty());
            qty = qty.add(q);
            qc = qc.add(qcQ);
            blocked = blocked.add(blQ);
            value = value.add(q.add(qcQ).add(blQ).multiply(nz(s.getCostPrice())));
        }
        return new BigDecimal[]{qty, qc, blocked, value};
    }

    /**
     * 按仓分组同一批台账行（M113）：返回 仓 → [非限制, 质检, 冻结, 金额]。
     *
     * <p>同一仓同一物料可能有多行（多批次 / 多库存状态），这里按仓合并。
     * {@code warehouseId} 为空的老脏行归 0 号仓，报表按其单列「未指定仓」。
     */
    private Map<Long, BigDecimal[]> byWarehouse(List<InvStock> stocks) {
        Map<Long, BigDecimal[]> grouped = new LinkedHashMap<>();
        for (InvStock s : stocks) {
            Long wh = s.getWarehouseId() == null ? 0L : s.getWarehouseId();
            BigDecimal[] acc = grouped.computeIfAbsent(wh,
                    k -> new BigDecimal[]{BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO});
            BigDecimal q = nz(s.getQuantity());
            BigDecimal qcQ = nz(s.getQcQty());
            BigDecimal blQ = nz(s.getBlockedQty());
            acc[0] = acc[0].add(q);
            acc[1] = acc[1].add(qcQ);
            acc[2] = acc[2].add(blQ);
            acc[3] = acc[3].add(q.add(qcQ).add(blQ).multiply(nz(s.getCostPrice())));
        }
        return grouped;
    }

    /**
     * 写入快照。overwrite=true 时刷新结存（变动捕获）；false 时已存在则跳过（历史回补不覆盖精确值）。
     * @return 是否实际新增/更新
     */
    private boolean upsert(Long materialId, LocalDate date, BigDecimal qty, BigDecimal qc, BigDecimal blocked,
                           BigDecimal value, boolean overwrite) {
        InvStockDaily existing = dailyMapper.selectOne(new LambdaQueryWrapper<InvStockDaily>()
                .eq(InvStockDaily::getMaterialId, materialId)
                .eq(InvStockDaily::getStatDate, date)
                .last("LIMIT 1"));
        if (existing == null) {
            InvStockDaily row = new InvStockDaily();
            row.setMaterialId(materialId);
            row.setStatDate(date);
            row.setQuantity(qty);
            row.setQcQty(qc);
            row.setBlockedQty(blocked);
            row.setStockValue(value.setScale(4, BigDecimal.ROUND_HALF_UP));
            dailyMapper.insert(row);
            return true;
        }
        if (overwrite) {
            existing.setQuantity(qty);
            existing.setQcQty(qc);
            existing.setBlockedQty(blocked);
            existing.setStockValue(value.setScale(4, BigDecimal.ROUND_HALF_UP));
            dailyMapper.updateById(existing);
        }
        return false;
    }

    /** 读取 [from, to] 的快照，按物料分组并按日期升序（含 from 之前的最后一条用于前向填充） */
    public Map<Long, List<InvStockDaily>> snapshots(LocalDate from, LocalDate to) {
        Map<Long, List<InvStockDaily>> result = new HashMap<>();
        List<InvStockDaily> rows = dailyMapper.selectList(new LambdaQueryWrapper<InvStockDaily>()
                .le(InvStockDaily::getStatDate, to)
                .orderByAsc(InvStockDaily::getStatDate));
        for (InvStockDaily row : rows) {
            result.computeIfAbsent(row.getMaterialId(), k -> new ArrayList<>()).add(row);
        }
        return result;
    }

    /** 前向填充：取不晚于 date 的最后一条快照值；没有则返回 null */
    public static BigDecimal valueAt(List<InvStockDaily> rows, LocalDate date) {
        BigDecimal value = null;
        for (InvStockDaily row : rows) {
            if (row.getStatDate().isAfter(date)) break;
            value = row.getStockValue();
        }
        return value;
    }

    /**
     * 写入仓库维度快照（M113）。overwrite 语义与物料级一致：
     * true = 变动捕获刷新当天值；false = 历史回补不覆盖变动时写入的精确值。
     */
    private boolean upsertWh(Long warehouseId, Long materialId, LocalDate date, BigDecimal qty, BigDecimal qc,
                             BigDecimal blocked, BigDecimal value, boolean overwrite) {
        InvStockDailyWh existing = dailyWhMapper.selectOne(new LambdaQueryWrapper<InvStockDailyWh>()
                .eq(InvStockDailyWh::getWarehouseId, warehouseId)
                .eq(InvStockDailyWh::getMaterialId, materialId)
                .eq(InvStockDailyWh::getStatDate, date)
                .last("LIMIT 1"));
        if (existing == null) {
            InvStockDailyWh row = new InvStockDailyWh();
            row.setWarehouseId(warehouseId);
            row.setMaterialId(materialId);
            row.setStatDate(date);
            row.setQuantity(qty);
            row.setQcQty(qc);
            row.setBlockedQty(blocked);
            row.setStockValue(value.setScale(4, BigDecimal.ROUND_HALF_UP));
            dailyWhMapper.insert(row);
            return true;
        }
        if (overwrite) {
            existing.setQuantity(qty);
            existing.setQcQty(qc);
            existing.setBlockedQty(blocked);
            existing.setStockValue(value.setScale(4, BigDecimal.ROUND_HALF_UP));
            dailyWhMapper.updateById(existing);
        }
        return false;
    }

    /**
     * 读 [from, to] 的仓级日汇总，按仓分组、按日期升序，并把「from 之前每物料最后一条」放在最前
     * （与物料级 {@link #snapshots} 的前向填充语义一致）。
     */
    public Map<Long, List<InvStockDailyWhMapper.DayTotal>> snapshotsWh(LocalDate from, LocalDate to) {
        Map<Long, List<InvStockDailyWhMapper.DayTotal>> result = new LinkedHashMap<>();
        List<InvStockDailyWhMapper.DayTotal> rows = new ArrayList<>();
        rows.addAll(dailyWhMapper.lastBeforeByWarehouse(from));
        rows.addAll(dailyWhMapper.sumByWarehouseDay(from, to));
        for (InvStockDailyWhMapper.DayTotal row : rows) {
            result.computeIfAbsent(row.getWarehouseId(), k -> new ArrayList<>()).add(row);
        }
        for (List<InvStockDailyWhMapper.DayTotal> list : result.values()) {
            list.sort(Comparator.comparing(InvStockDailyWhMapper.DayTotal::getStatDate));
        }
        return result;
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }
}
