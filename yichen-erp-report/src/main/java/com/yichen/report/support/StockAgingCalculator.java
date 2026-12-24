package com.yichen.report.support;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * 存货库龄 FIFO 回放（M72，见 {@code docs/stock-aging-design.md} §4.1）。
 *
 * <p><b>纯函数、不依赖 Spring</b>：单测直接喂流水就能验算法，不用起容器。这是本里程碑最容易写错的一块，
 * 所以刻意把它从 Service 里剥出来。</p>
 *
 * <p>三条不变量（任何一个破了都会让报表变成「看着对、数不对」）：</p>
 * <ol>
 *   <li><b>层数量合计恒等于台账数量</b>：回放少了补「无入库日期」层，回放多了从最早层裁掉；
 *       差额原样记在 {@code reconQty} 上暴露，不静默抹平（坑 40/75 同族）。</li>
 *   <li><b>FIFO 只吃队首</b>：先入先出，出库永远从最早那层扣。</li>
 *   <li><b>队列空时的出库单独计数</b>：先出后入/负库存属数据异常，记 {@code overIssuedQty}，不抛异常、也不补负层
 *       （负层会让「合计 = 台账」这条不变量变成负数量，下游全乱）。</li>
 * </ol>
 */
public final class StockAgingCalculator {

    public static final String B0_30 = "0-30";
    public static final String B31_60 = "31-60";
    public static final String B61_90 = "61-90";
    public static final String B91_180 = "91-180";
    public static final String B180 = "180+";
    public static final String NO_DATE = "NO_DATE";

    /** 六档，顺序即前端展示顺序 */
    public static final List<String> BUCKETS = List.of(B0_30, B31_60, B61_90, B91_180, B180, NO_DATE);

    public static final String NORMAL = "NORMAL";
    public static final String SLOW = "SLOW";
    public static final String DEAD = "DEAD";
    public static final String UNKNOWN = "UNKNOWN";

    /** 慢动销阈值：停用 ≥ 90 天 */
    public static final int SLOW_DAYS = 90;
    /** 呆滞阈值：停用 ≥ 180 天 */
    public static final int DEAD_DAYS = 180;

    private StockAgingCalculator() {
    }

    /**
     * 一条参与回放的流水。
     *
     * @param time 业务时间（{@code trans_time}，为空时调用方已回退到 {@code created_time}）
     * @param qty  入正出负
     */
    public record Tx(LocalDateTime time, BigDecimal qty, String bizNo) {
    }

    /** 一层（对外只读） */
    public record Layer(LocalDateTime inTime, BigDecimal qty, String bizNo) {
    }

    /**
     * 回放结果。
     *
     * @param layers       层，顺序为「最早 → 最新」；「无入库日期」层若存在会排在最后（{@code inTime = null}）
     * @param reconQty     台账 − 回放（正：台账多，已补无日期层；负：流水多，已裁最早层）
     * @param overIssuedQty 队列空时仍要出的量
     */
    public record Result(List<Layer> layers, BigDecimal reconQty, BigDecimal overIssuedQty) {
    }

    /**
     * 回放一个结存键。
     *
     * @param stockQty 台账结存数量（{@code inv_stock.quantity}）
     * @param txs      该键的流水，<b>必须已按 (time, id) 升序</b>（排序放 SQL 里做，这里不再排）
     */
    public static Result replay(BigDecimal stockQty, List<Tx> txs) {
        Deque<MutableLayer> queue = new ArrayDeque<>();
        BigDecimal overIssued = BigDecimal.ZERO;

        if (txs != null) {
            for (Tx tx : txs) {
                if (tx == null || tx.qty() == null || tx.qty().signum() == 0) {
                    continue;
                }
                if (tx.qty().signum() > 0) {
                    queue.addLast(new MutableLayer(tx.time(), tx.qty(), tx.bizNo()));
                    continue;
                }
                BigDecimal need = tx.qty().negate();
                while (need.signum() > 0 && !queue.isEmpty()) {
                    MutableLayer head = queue.peekFirst();
                    BigDecimal take = head.qty.min(need);
                    head.qty = head.qty.subtract(take);
                    need = need.subtract(take);
                    if (head.qty.signum() == 0) {
                        queue.pollFirst();
                    }
                }
                if (need.signum() > 0) {
                    overIssued = overIssued.add(need);
                }
            }
        }

        BigDecimal replayed = queue.stream()
                .map(l -> l.qty)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal stock = stockQty == null ? BigDecimal.ZERO : stockQty;
        BigDecimal recon = stock.subtract(replayed);

        if (recon.signum() > 0) {
            // 台账比流水多：历史直改台账（期初、修正）没有对应流水，整段只能算「不知道什么时候进的」
            queue.addLast(new MutableLayer(null, recon, null));
        } else if (recon.signum() < 0) {
            // 流水比台账多：按 FIFO 从最早层裁掉，保证「层合计 = 台账」
            BigDecimal cut = recon.negate();
            while (cut.signum() > 0 && !queue.isEmpty()) {
                MutableLayer head = queue.peekFirst();
                BigDecimal take = head.qty.min(cut);
                head.qty = head.qty.subtract(take);
                cut = cut.subtract(take);
                if (head.qty.signum() == 0) {
                    queue.pollFirst();
                }
            }
        }

        List<Layer> layers = new ArrayList<>(queue.size());
        for (MutableLayer l : queue) {
            if (l.qty.signum() > 0) {
                layers.add(new Layer(l.inTime, l.qty, l.bizNo));
            }
        }
        return new Result(layers, recon, overIssued);
    }

    /** 层龄天数；无入库日期返回 null */
    public static Long ageDaysOf(LocalDateTime inTime, LocalDate asOf) {
        if (inTime == null || asOf == null) {
            return null;
        }
        return ChronoUnit.DAYS.between(inTime.toLocalDate(), asOf);
    }

    /** 档位映射；我要保证「31 → 31-60」「30 → 0-30」这种边界不重叠、不漏 */
    public static String bucketOf(Long ageDays) {
        if (ageDays == null) {
            return NO_DATE;
        }
        long d = Math.max(0, ageDays);
        if (d <= 30) {
            return B0_30;
        }
        if (d <= 60) {
            return B31_60;
        }
        if (d <= 90) {
            return B61_90;
        }
        if (d <= 180) {
            return B91_180;
        }
        return B180;
    }

    /** 呆滞标记：按「停用天数」分四档；{@code idleDays = null} 是「没有任何时间信息」 */
    public static String idleTagOf(Long idleDays) {
        if (idleDays == null) {
            return UNKNOWN;
        }
        if (idleDays >= DEAD_DAYS) {
            return DEAD;
        }
        if (idleDays >= SLOW_DAYS) {
            return SLOW;
        }
        return NORMAL;
    }

    /** 金额 = 数量 × 单价，4 位 HALF_UP（与 M40 估值表一致） */
    public static BigDecimal amountOf(BigDecimal qty, BigDecimal costPrice) {
        BigDecimal q = qty == null ? BigDecimal.ZERO : qty;
        BigDecimal p = costPrice == null ? BigDecimal.ZERO : costPrice;
        return q.multiply(p).setScale(4, RoundingMode.HALF_UP);
    }

    /** 可变层：FIFO 扣减时直接改队首的 qty，最后再转成不可变 record */
    private static final class MutableLayer {
        private final LocalDateTime inTime;
        private BigDecimal qty;
        private final String bizNo;

        private MutableLayer(LocalDateTime inTime, BigDecimal qty, String bizNo) {
            this.inTime = inTime;
            this.qty = qty;
            this.bizNo = bizNo;
        }
    }
}
