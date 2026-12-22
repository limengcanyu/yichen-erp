package com.yichen.inventory.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.inventory.entity.InvStock;
import com.yichen.inventory.entity.InvStockDaily;
import com.yichen.inventory.entity.InvTransaction;
import com.yichen.inventory.mapper.InvStockDailyMapper;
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
    private final InvTransactionMapper transactionMapper;

    /** 库存变动后调用（在调用方事务内），把该物料当天结存刷新为最新值 */
    @Transactional(rollbackFor = Exception.class)
    public void capture(LocalDate date, Long materialId) {
        try {
            BigDecimal[] totals = totalsOf(materialId);
            upsert(materialId, date, totals[0], totals[1], totals[2], totals[3], true);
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
        return dailyMapper.delete(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<InvStockDaily>()
                .eq(InvStockDaily::getStatDate, date)
                .in(InvStockDaily::getMaterialId, materialIds));
    }

    public int backfill(LocalDate from, LocalDate to) {
        int inserted = 0;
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
                for (InvTransaction tx : list) {
                    LocalDateTime t = tx.getCreatedTime();
                    if (t == null) continue;
                    LocalDate d = t.toLocalDate();
                    BigDecimal q = nz(tx.getQuantity());
                    BigDecimal c = nz(tx.getCostAmount());
                    // 数量按库存状态分别累加；金额按符号扣减（出库为负、入库/盘盈为正），三状态共同承担成本
                    switch (statusOf(tx)) {
                        case "QC" -> qc = qc.add(q);
                        case "BLOCKED" -> blocked = blocked.add(q);
                        default -> qty = qty.add(q);
                    }
                    value = value.add(q.signum() < 0 ? c.negate() : c);
                    if (!d.isBefore(from) && !d.isAfter(to)) {
                        if (upsert(materialId, d, qty, qc, blocked, value, false)) inserted++;
                    }
                }
                // 区间期初：若区间首日之前无快照，补一条"截至首日前"的结存，供前向填充取初值
                if (!txs.isEmpty()) {
                    BigDecimal[] init = initialBalances(list, from);
                    if (upsert(materialId, from, init[0], init[1], init[2], init[3], false)) inserted++;
                }
            }
        } catch (Exception ex) {
            log.warn("库存日结快照回补失败 from={} to={}: {}", from, to, ex.getMessage());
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
    private BigDecimal[] totalsOf(Long materialId) {
        List<InvStock> stocks = stockMapper.selectList(new LambdaQueryWrapper<InvStock>()
                .eq(InvStock::getMaterialId, materialId));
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

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }
}
