package com.yichen.report.service;

import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.report.dto.AgingBucket;
import com.yichen.report.dto.AgingLayer;
import com.yichen.report.dto.StockAgingResponse;
import com.yichen.report.dto.StockAgingRow;
import com.yichen.report.mapper.StockAgingMapper;
import com.yichen.report.support.StockAgingCalculator;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 存货库龄与呆滞分析（M72，见 {@code docs/stock-aging-design.md}）。
 *
 * <p>流程：取结存键 → 取这些键的非限制流水 → 逐键 FIFO 回放（{@link StockAgingCalculator}）→ 组装行
 * → <b>先在全量上算汇总</b> → 再筛视图（分档 / 呆滞）→ 排序 → 分页。</p>
 *
 * <p>汇总与分页的先后顺序不能反：分档汇总只算当前页是坑 41 的翻版（`pageSize = 20` 时六档加起来
 * 只有 20 行的钱）。</p>
 */
@Service
@RequiredArgsConstructor
public class StockAgingService {

    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 200;
    /** 回放流水上限：20 万条 × 每条约 200 字节 ≈ 40MB，属于安全区；超了请缩范围（设计 D10） */
    private static final long TX_LIMIT = 200_000L;
    private static final String DEFAULT_BATCH = "DEFAULT";
    /** 明细每行最多带多少层（设计 §4.3） */
    private static final int MAX_DETAIL_LAYERS = 20;

    private static final String TAG_NORMAL = StockAgingCalculator.NORMAL;
    private static final String TAG_SLOW = StockAgingCalculator.SLOW;
    private static final String TAG_DEAD = StockAgingCalculator.DEAD;
    private static final String TAG_UNKNOWN = StockAgingCalculator.UNKNOWN;
    private static final Set<String> TAGS = Set.of(TAG_NORMAL, TAG_SLOW, TAG_DEAD, TAG_UNKNOWN);
    private static final Set<String> SORTS = Set.of("amount", "age");

    private final StockAgingMapper agingMapper;

    /**
     * 库龄报表。
     *
     * @param asOf 只允许今天：{@code inv_stock} 只有当前值，拿今天的分层去套历史结存会得到一个假数（设计 D12）
     */
    public StockAgingResponse aging(Long warehouseId, String keyword, String bucket, String idleTag,
                                    String sort, Integer pageNum, Integer pageSize, LocalDate asOf) {
        LocalDate today = LocalDate.now();
        if (asOf != null && !asOf.equals(today)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "库龄只支持当前时点，asOf 只能是今天（" + today + "）");
        }
        String bucketFilter = normalizeBucket(bucket);
        String tagFilter = normalizeTag(idleTag);
        String sortKey = StringUtils.hasText(sort) ? sort.trim() : "amount";
        if (!SORTS.contains(sortKey)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "排序只能是 amount（按金额）或 age（按库龄）");
        }
        int page = pageNum == null || pageNum < 1 ? 1 : pageNum;
        int size = pageSize == null || pageSize < 1 ? DEFAULT_PAGE_SIZE : Math.min(pageSize, MAX_PAGE_SIZE);

        StockAgingResponse resp = new StockAgingResponse();
        resp.setAsOf(today);
        resp.setPageNum(page);
        resp.setPageSize(size);

        List<StockAgingMapper.StockKeyRow> keys = agingMapper.selectStockKeys(
                warehouseId, likeOf(keyword));
        if (keys.isEmpty()) {
            resp.getBuckets().addAll(emptyBuckets());
            return resp;
        }

        Set<Long> materialIds = new LinkedHashSet<>();
        Set<Long> warehouseIds = new LinkedHashSet<>();
        for (StockAgingMapper.StockKeyRow k : keys) {
            materialIds.add(k.getMaterialId());
            if (k.getWarehouseId() != null) {
                warehouseIds.add(k.getWarehouseId());
            }
        }
        List<Long> matList = new ArrayList<>(materialIds);
        List<Long> whList = new ArrayList<>(warehouseIds);
        LocalDateTime asOfEnd = today.plusDays(1).atStartOfDay().minusNanos(1);

        long txCount = agingMapper.countTransactions(matList, whList, asOfEnd);
        if (txCount > TX_LIMIT) {
            resp.setTxLimitExceeded(true);
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "待回放的库存流水 " + txCount + " 条，超过上限 " + TX_LIMIT + " 条，请按仓库或物料关键字缩小范围");
        }
        List<StockAgingMapper.TxAging> txs = agingMapper.selectTransactions(matList, whList, asOfEnd);
        Map<Key, List<StockAgingCalculator.Tx>> byKey = groupTxs(txs);
        Map<Key, LocalDateTime> lastOut = lastOutMap(agingMapper.selectLastOut(matList, whList, asOfEnd));
        resp.setTxCount(txs.size());

        // ---------------- 逐键回放 + 组装行（范围全集，未做视图筛选）
        List<StockAgingRow> all = new ArrayList<>(keys.size());
        for (StockAgingMapper.StockKeyRow k : keys) {
            all.add(buildRow(k, byKey.get(keyOf(k)), lastOut.get(keyOf(k)), today));
        }

        // ---------------- 汇总：台账口径（范围全集，不随视图变）
        BigDecimal ledgerQty = BigDecimal.ZERO;
        BigDecimal ledgerAmount = BigDecimal.ZERO;
        BigDecimal reconQty = BigDecimal.ZERO;
        BigDecimal overIssued = BigDecimal.ZERO;
        BigDecimal qc = BigDecimal.ZERO;
        BigDecimal blocked = BigDecimal.ZERO;
        BigDecimal locked = BigDecimal.ZERO;
        for (StockAgingRow r : all) {
            ledgerQty = ledgerQty.add(nz(r.getStockQty()));
            ledgerAmount = ledgerAmount.add(nz(r.getAmount()));
            reconQty = reconQty.add(nz(r.getReconQty()));
            overIssued = overIssued.add(nz(r.getOverIssuedQty()));
            qc = qc.add(nz(r.getQcQty()));
            blocked = blocked.add(nz(r.getBlockedQty()));
            locked = locked.add(nz(r.getLockedQty()));
        }

        // ---------------- 视图筛选（分档 / 呆滞）
        List<StockAgingRow> view = new ArrayList<>(all.size());
        for (StockAgingRow r : all) {
            if (bucketFilter != null && !hasBucket(r, bucketFilter)) {
                continue;
            }
            if (tagFilter != null && !tagFilter.equals(r.getIdleTag())) {
                continue;
            }
            view.add(r);
        }

        // ---------------- 汇总：视图口径（分档汇总必须在这里算，不能等分页）
        Map<String, AgingBucket> bucketMap = new LinkedHashMap<>();
        for (String b : StockAgingCalculator.BUCKETS) {
            AgingBucket ab = new AgingBucket();
            ab.setBucket(b);
            bucketMap.put(b, ab);
        }
        Map<String, Set<Integer>> bucketRows = new HashMap<>();
        BigDecimal filteredQty = BigDecimal.ZERO;
        BigDecimal filteredAmount = BigDecimal.ZERO;
        BigDecimal slowQty = BigDecimal.ZERO;
        BigDecimal slowAmount = BigDecimal.ZERO;
        BigDecimal deadQty = BigDecimal.ZERO;
        BigDecimal deadAmount = BigDecimal.ZERO;
        BigDecimal unknownQty = BigDecimal.ZERO;
        BigDecimal unknownAmount = BigDecimal.ZERO;
        long slowRows = 0;
        long deadRows = 0;
        long unknownRows = 0;
        for (int i = 0; i < view.size(); i++) {
            StockAgingRow r = view.get(i);
            BigDecimal qty = nz(r.getStockQty());
            BigDecimal amt = nz(r.getAmount());
            filteredQty = filteredQty.add(qty);
            filteredAmount = filteredAmount.add(amt);

            // 用「完整层」的档位汇总（bucketQtyMap），不能用 ageDetail——后者只带最近 20 层，
            // 拿它算汇总会让「六档 qty 之和 == filteredQty」这条不变量在多批次老物料上悄悄破掉
            for (Map.Entry<String, BigDecimal> be : r.getBucketQtyMap().entrySet()) {
                AgingBucket ab = bucketMap.get(be.getKey());
                if (ab == null) {
                    continue;
                }
                BigDecimal lq = nz(be.getValue());
                if (lq.signum() == 0) {
                    continue;
                }
                ab.setQty(ab.getQty().add(lq));
                // 行内同一单价，所以档位金额 = 档位数量 × 单价
                ab.setAmount(ab.getAmount().add(StockAgingCalculator.amountOf(lq, r.getCostPrice())));
                bucketRows.computeIfAbsent(be.getKey(), k -> new HashSet<>()).add(i);
            }

            if (TAG_SLOW.equals(r.getIdleTag())) {
                slowQty = slowQty.add(qty);
                slowAmount = slowAmount.add(amt);
                slowRows++;
            } else if (TAG_DEAD.equals(r.getIdleTag())) {
                deadQty = deadQty.add(qty);
                deadAmount = deadAmount.add(amt);
                deadRows++;
            } else if (TAG_UNKNOWN.equals(r.getIdleTag())) {
                unknownQty = unknownQty.add(qty);
                unknownAmount = unknownAmount.add(amt);
                unknownRows++;
            }
        }
        for (Map.Entry<String, AgingBucket> e : bucketMap.entrySet()) {
            Set<Integer> rows = bucketRows.get(e.getKey());
            e.getValue().setRowCount(rows == null ? 0 : rows.size());
            resp.getBuckets().add(e.getValue());
        }

        resp.setLedgerTotalQty(ledgerQty.setScale(4, RoundingMode.HALF_UP));
        resp.setLedgerTotalAmount(ledgerAmount.setScale(4, RoundingMode.HALF_UP));
        resp.setFilteredQty(filteredQty.setScale(4, RoundingMode.HALF_UP));
        resp.setFilteredAmount(filteredAmount.setScale(4, RoundingMode.HALF_UP));
        resp.setReconQty(reconQty.setScale(4, RoundingMode.HALF_UP));
        resp.setOverIssuedQty(overIssued.setScale(4, RoundingMode.HALF_UP));
        resp.setQcQty(qc.setScale(4, RoundingMode.HALF_UP));
        resp.setBlockedQty(blocked.setScale(4, RoundingMode.HALF_UP));
        resp.setLockedQty(locked.setScale(4, RoundingMode.HALF_UP));
        resp.setSlowQty(slowQty.setScale(4, RoundingMode.HALF_UP));
        resp.setSlowAmount(slowAmount.setScale(4, RoundingMode.HALF_UP));
        resp.setSlowRowCount(slowRows);
        resp.setDeadQty(deadQty.setScale(4, RoundingMode.HALF_UP));
        resp.setDeadAmount(deadAmount.setScale(4, RoundingMode.HALF_UP));
        resp.setDeadRowCount(deadRows);
        resp.setUnknownQty(unknownQty.setScale(4, RoundingMode.HALF_UP));
        resp.setUnknownAmount(unknownAmount.setScale(4, RoundingMode.HALF_UP));
        resp.setUnknownRowCount(unknownRows);

        // ---------------- 排序 + 分页（排序带兜底键，否则金额相同的行会让分页抖动）
        Comparator<StockAgingRow> comparator = "age".equals(sortKey)
                ? Comparator.comparing((StockAgingRow r) -> r.getWeightedAgeDays() == null ? -1L : r.getWeightedAgeDays())
                .reversed()
                : Comparator.comparing((StockAgingRow r) -> nz(r.getAmount())).reversed();
        comparator = comparator
                .thenComparing(r -> r.getMaterialCode() == null ? "" : r.getMaterialCode())
                .thenComparing(r -> r.getBatchNo() == null ? "" : r.getBatchNo());
        view.sort(comparator);

        resp.setTotal(view.size());
        int from = Math.min((page - 1) * size, view.size());
        int to = Math.min(from + size, view.size());
        resp.setRows(new ArrayList<>(view.subList(from, to)));
        return resp;
    }

    /** 组装一行：回放 + 层龄 + 档位 + 呆滞标记 */
    private StockAgingRow buildRow(StockAgingMapper.StockKeyRow k,
                                   List<StockAgingCalculator.Tx> txs,
                                   LocalDateTime lastOutTime, LocalDate asOf) {
        StockAgingRow row = new StockAgingRow();
        row.setMaterialId(k.getMaterialId());
        row.setMaterialCode(k.getMaterialCode());
        row.setMaterialName(k.getMaterialName());
        row.setUnit(k.getUnit());
        row.setWarehouseId(k.getWarehouseId());
        row.setWarehouseName(k.getWarehouseName());
        row.setBatchNo(StringUtils.hasText(k.getBatchNo()) ? k.getBatchNo() : DEFAULT_BATCH);
        row.setStockQty(scale4(k.getQuantity()));
        row.setCostPrice(scale4(k.getCostPrice()));
        row.setAmount(StockAgingCalculator.amountOf(k.getQuantity(), k.getCostPrice()));
        row.setQcQty(scale4(k.getQcQty()));
        row.setBlockedQty(scale4(k.getBlockedQty()));
        row.setLockedQty(scale4(k.getLockedQty()));

        StockAgingCalculator.Result replay = StockAgingCalculator.replay(k.getQuantity(), txs);
        row.setReconQty(scale4(replay.reconQty()));
        row.setOverIssuedQty(scale4(replay.overIssuedQty()));

        List<AgingLayer> layers = new ArrayList<>(replay.layers().size());
        Long oldest = null;
        Long newest = null;
        BigDecimal weightedSum = BigDecimal.ZERO;
        BigDecimal weightedQty = BigDecimal.ZERO;
        boolean anyNoDate = false;
        for (StockAgingCalculator.Layer l : replay.layers()) {
            AgingLayer al = new AgingLayer();
            al.setInTime(l.inTime());
            al.setQty(scale4(l.qty()));
            al.setBizNo(l.bizNo());
            Long age = StockAgingCalculator.ageDaysOf(l.inTime(), asOf);
            al.setAgeDays(age);
            al.setBucket(StockAgingCalculator.bucketOf(age));
            layers.add(al);
            row.getBucketQtyMap().merge(al.getBucket(), nz(l.qty()), BigDecimal::add);
            if (age == null) {
                anyNoDate = true;
                continue;
            }
            oldest = oldest == null ? age : Math.max(oldest, age);
            newest = newest == null ? age : Math.min(newest, age);
            weightedSum = weightedSum.add(nz(l.qty()).multiply(BigDecimal.valueOf(age)));
            weightedQty = weightedQty.add(nz(l.qty()));
        }
        row.setOldestAgeDays(oldest);
        row.setNewestAgeDays(newest);
        // 加权只算「有时间」的层：把无入库日期当 0 天会把整行平均库龄压低，这是最不该出现的误读
        row.setWeightedAgeDays(weightedQty.signum() > 0
                ? weightedSum.divide(weightedQty, 0, RoundingMode.HALF_UP).longValue() : null);
        row.setOldestBucket(StockAgingCalculator.bucketOf(oldest));
        row.setLayerCount(layers.size());
        row.setHasNoDateLayer(anyNoDate);
        // 只带最近 20 层（层是最早→最新，取尾部）
        row.setAgeDetail(layers.size() <= MAX_DETAIL_LAYERS ? layers
                : new ArrayList<>(layers.subList(layers.size() - MAX_DETAIL_LAYERS, layers.size())));

        row.setLastOutDate(lastOutTime);
        Long idle;
        if (lastOutTime != null) {
            idle = Math.max(0, ChronoUnit.DAYS.between(lastOutTime.toLocalDate(), asOf));
        } else {
            idle = oldest; // 从未消耗过：按最老层算「躺了多久」；连层都没有时间就是 UNKNOWN
        }
        row.setIdleDays(idle);
        row.setIdleTag(StockAgingCalculator.idleTagOf(idle));
        return row;
    }

    /** 该行在指定档位是否有量（{@code bucket} 筛选是行级的，见设计 D16） */
    private boolean hasBucket(StockAgingRow row, String bucket) {
        BigDecimal q = row.getBucketQtyMap().get(bucket);
        return q != null && q.signum() > 0;
    }

    private Map<Key, List<StockAgingCalculator.Tx>> groupTxs(List<StockAgingMapper.TxAging> txs) {
        Map<Key, List<StockAgingCalculator.Tx>> map = new LinkedHashMap<>();
        for (StockAgingMapper.TxAging t : txs) {
            map.computeIfAbsent(Key.of(t.getMaterialId(), t.getWarehouseId(), t.getBatchNo()),
                            k -> new ArrayList<>())
                    .add(new StockAgingCalculator.Tx(t.getTxTime(), t.getQuantity(), t.getBizNo()));
        }
        return map;
    }

    private Map<Key, LocalDateTime> lastOutMap(List<StockAgingMapper.LastOutRow> rows) {
        Map<Key, LocalDateTime> map = new HashMap<>();
        for (StockAgingMapper.LastOutRow r : rows) {
            if (r.getLastOutTime() != null) {
                map.put(Key.of(r.getMaterialId(), r.getWarehouseId(), r.getBatchNo()), r.getLastOutTime());
            }
        }
        return map;
    }

    private static Key keyOf(StockAgingMapper.StockKeyRow k) {
        return Key.of(k.getMaterialId(), k.getWarehouseId(), k.getBatchNo());
    }

    private static List<AgingBucket> emptyBuckets() {
        List<AgingBucket> list = new ArrayList<>();
        for (String b : StockAgingCalculator.BUCKETS) {
            AgingBucket ab = new AgingBucket();
            ab.setBucket(b);
            list.add(ab);
        }
        return list;
    }

    private String normalizeBucket(String bucket) {
        if (!StringUtils.hasText(bucket)) {
            return null;
        }
        String b = bucket.trim();
        if (!StockAgingCalculator.BUCKETS.contains(b)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "分档只能是 " + String.join(" / ", StockAgingCalculator.BUCKETS));
        }
        return b;
    }

    private String normalizeTag(String idleTag) {
        if (!StringUtils.hasText(idleTag)) {
            return null;
        }
        String t = idleTag.trim().toUpperCase();
        if (!TAGS.contains(t)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "呆滞标记只能是 NORMAL / SLOW / DEAD / UNKNOWN");
        }
        return t;
    }

    private static String likeOf(String keyword) {
        if (!StringUtils.hasText(keyword)) {
            return null;
        }
        return "%" + keyword.trim() + "%";
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static BigDecimal scale4(BigDecimal v) {
        return nz(v).setScale(4, RoundingMode.HALF_UP);
    }

    /** 结存键：{@code batch_no} 允许 NULL，统一归一成 DEFAULT 才能与流水分组对上 */
    private record Key(Long materialId, Long warehouseId, String batchNo) {
        static Key of(Long materialId, Long warehouseId, String batchNo) {
            return new Key(materialId, warehouseId,
                    StringUtils.hasText(batchNo) ? batchNo : DEFAULT_BATCH);
        }
    }
}
