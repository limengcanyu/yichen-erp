package com.yichen.inventory.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 成本重估两侧对照视图（M129，见 {@code docs/revaluation-repair-design.md}）。
 *
 * <p>回答一个问题：「重估单说应记 A、凭证说记了 B，A − B = 835.34 的缺口到底在哪几张单上」。
 * 所以四列并排给出，而不是只给一个差额：
 * <ul>
 *   <li>{@code inStockAmount}：Σ{@code diff_amount}（在库差额，进 1405）；</li>
 *   <li>{@code realizedAmount}：Σ{@code realized_diff_amount}（已实现差额，进 6401）；</li>
 *   <li>{@code flowAmount}：流水侧已落账（{@code COST_ADJ} + {@code COST_REALIZED}）；</li>
 *   <li>{@code voucherAmount}：凭证侧 5002 净贷。</li>
 * </ul>
 */
@Data
public class RevaluationReconcileView {

    private String period;
    private LocalDate from;
    private LocalDate to;

    /** 本期重估单张数 */
    private long docCount;

    /** Σ diff_amount（在库差额） */
    private BigDecimal inStockAmount = BigDecimal.ZERO;
    /** Σ realized_diff_amount（已实现差额） */
    private BigDecimal realizedAmount = BigDecimal.ZERO;
    /** 单应记合计 = 在库 + 已实现 */
    private BigDecimal expectedAmount = BigDecimal.ZERO;
    /** 流水侧已落账金额（COST_ADJ + COST_REALIZED） */
    private BigDecimal flowAmount = BigDecimal.ZERO;
    /** 凭证侧 5002 净贷 */
    private BigDecimal voucherAmount = BigDecimal.ZERO;

    /** 缺口清单：已实现却漏记流水 */
    private GapBucket missingRealizedFlows = new GapBucket();
    /** 缺口清单：一整套凭证都没有 */
    private GapBucket missingVouchers = new GapBucket();
    /** 缺口清单：有凭证但对方科目记错（真机是记到 5001） */
    private GapBucket wrongCounterSubject = new GapBucket();

    /**
     * 流水侧残差 = 单应记 − 流水 − 漏记流水。
     * <p>正常恒为 0。不为 0 说明出现了三类缺口之外的新形态（流水金额被改过、期间取数口径不一致）——
     * 这时补账按钮不该可用，补了也补不平。
     */
    private BigDecimal flowResidual = BigDecimal.ZERO;
    /** 凭证侧残差 = 单应记 − 凭证 − 缺凭证 − 对方科目差；同样应恒为 0 */
    private BigDecimal voucherResidual = BigDecimal.ZERO;
    /** 两侧是否都平（两个残差都 &lt; 0.01） */
    private boolean identityHolds = true;

    /** 是否存在可自动补的缺口 */
    private boolean repairable;
    /** 给前端的一句话结论 */
    private String message;

    private List<GapRow> rows = new ArrayList<>();

    /** 一类缺口的汇总（单号最多回 200 个，超出置 {@code truncated}） */
    @Data
    public static class GapBucket {
        private String code;
        private String label;
        private long docCount;
        private BigDecimal amount = BigDecimal.ZERO;
        private List<String> docNos = new ArrayList<>();
        private boolean truncated;
    }

    /** 逐单对照行（只列有缺口的单，避免 336 张全灌给前端） */
    @Data
    public static class GapRow {
        private String docNo;
        private String workOrderNo;
        private LocalDate bizDate;
        private BigDecimal inStockAmount = BigDecimal.ZERO;
        private BigDecimal realizedAmount = BigDecimal.ZERO;
        private BigDecimal expectedAmount = BigDecimal.ZERO;
        /** 该单凭证 5002 净贷；无凭证为 null */
        private BigDecimal voucherNetCr;
        /**
         * 缺口类型（可多个）：MISSING_REALIZED_FLOW / MISSING_VOUCHER / WRONG_COUNTER_SUBJECT。
         * <p>必须允许同时存在：真机 {@code CA20261218-006} 既漏了已实现流水，凭证又把对方科目记成 5001，
         * 用「选一个」的判定会漏掉另一类（第一版就是这么漏的）。
         */
        private List<String> gapTypes = new ArrayList<>();
        private BigDecimal gapAmount = BigDecimal.ZERO;
    }
}
