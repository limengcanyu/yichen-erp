package com.yichen.sales.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 销售承诺达成率汇总（M29）。
 *
 * <p>两个口径的分界必须记住：**达成率看已结案**（发了、看有没有按期），**预警看未结案**（该发还没发）。
 * 同一行只能落在其中一边，所以 {@code closedLines + openLines + noDeliveryDateLines = promisedLines}。
 */
@Data
public class PromiseAttainmentView {

    private LocalDate from;
    private LocalDate to;
    /** 临期判定窗口（天），默认 3 */
    private int dueSoonDays;

    /**
     * 基准：{@code REQUEST} 客户要求日（{@code delivery_date}）/ {@code COMMIT} 我方承诺日（{@code promised_date}）。
     *
     * <p>两个基准回答的是两个问题，达成率不是同一个数：客户要求日是「客户期望哪天到」，
     * 我方承诺日是「我们答应了哪天交完」。行业口径（APICS / SAP SD / Oracle OM）两者并存、按需切换。
     */
    private String basis;
    /** 维度：{@code NONE}（总览）/ {@code CUSTOMER} / {@code MATERIAL} / {@code SALESMAN} */
    private String dimension;
    /** 维度聚合行；{@code dimension = NONE} 时为空列表 */
    private List<PromiseBasisRow> rows;

    /**
     * 未填基准日的行数（M141）：按「客户要求日落在本期、但我方承诺日为空」统计。
     *
     * <p>这些行<b>不进达成率分母</b>——没有基准日就没有「准时」可言。单列出来是为了把
     * 「承诺在系统里没留痕」这个数据质量问题摆到台面上，而不是让它表现为「承诺行数很少」。
     */
    private int missingBasisLines;
    /** 未填基准日行的金额合计 */
    private BigDecimal missingBasisAmount;

    /**
     * 随订单 CLOSED 而终止的未发完行数（M141）。
     *
     * <p>关闭是「主动放弃履行」，算进达成率会把主动放弃判成违约，进逾期清单又会永远清不掉，
     * 所以既不入分母也不进清单，单列提示。
     */
    private int closedUnfinishedLines;

    /** 区间内承诺行总数（含已结案、未结案、数据异常三类） */
    private int promisedLines;

    /** 已结案：已交付且能查出最后出库日，是达成率的分母 */
    private int closedLines;
    /** 按期：最后出库日 <= 承诺日 */
    private int onTimeLines;
    /** 逾期完成：最后出库日 > 承诺日 */
    private int lateLines;

    /**
     * 达成率 = onTime / closed，保留 4 位小数。
     * <b>closedLines = 0 时为 null，不是 0</b>——0 的含义是「一单都没守住」，与「无可评行」相反。
     */
    private BigDecimal attainmentRate;
    /** 逾期行的平均延迟天数，保留 1 位小数；无逾期行为 null */
    private BigDecimal avgLateDays;
    /** 逾期行的最大延迟天数；无逾期为 0 */
    private int maxLateDays;

    /** 未结案：还没交完 */
    private int openLines;
    /** 未结案里承诺日已过的行数（该追的就是这些） */
    private int openOverdueLines;
    /** 未结案里承诺日落在 [今天, 今天+dueSoonDays] 的行数 */
    private int openDueSoonLines;

    /**
     * 数据异常行：已交付但查不到任何 APPROVED 出库单（历史数据/直改库残留）。
     * 既不能当按期（达成率虚高），也不能进分母（除零），所以单列并由页面提示。
     */
    private int noDeliveryDateLines;

    /** 逾期延迟分档（1-3 / 4-7 / 8+ 天），固定三档 */
    private List<LateBucket> byLateBucket;

    @Data
    public static class LateBucket {
        private String bucket;
        private int lines;

        public LateBucket() {
        }

        public LateBucket(String bucket, int lines) {
            this.bucket = bucket;
            this.lines = lines;
        }
    }
}
