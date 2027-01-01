package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 存货缺口单据重记账结果（M131）。
 *
 * <p>四个计数分开列：{@code repaired} 是本次真出了凭证的，{@code skipped} 是幂等命中（已有
 * {@code -REBOOK} 凭证），{@code skippedZeroAmount} 是金额为 0 的单（坑 45：0 金额不能当"补过了"
 * 计进 repaired），{@code failed} 是期间已关账等原因没能落账的。分开列是为了让「重跑显示成功
 * 但凭证数不变」这种假象一眼看得出来。</p>
 */
@Data
public class StockGapRebookResult {

    private LocalDate asOf;

    /** 命中的可修项数（= repaired + skipped + skippedZeroAmount + failed） */
    private long requested;

    /** 本次新建凭证的张数 */
    private long repaired;
    /** 已有 {@code -REBOOK} 凭证而跳过 */
    private long skipped;
    /** 金额为 0 而跳过（不写 0 金额凭证） */
    private long skippedZeroAmount;
    /** 失败（如期间已关账、原凭证行缺失） */
    private long failed;

    /** 补记金额合计（带符号，与缺口 diff 同向） */
    private BigDecimal repairedAmount = BigDecimal.ZERO;

    /** 其中因原期间已关账而记入当期的张数（M133）；0 表示全部按原业务日期落账 */
    private long carriedForward;

    private String message;

    private List<Item> items = new ArrayList<>();

    @Data
    public static class Item {
        private String docNo;
        /** VOIDED / MISSING（处置依据） */
        private String action;
        /** CREATED / SKIPPED / SKIPPED_ZERO / FAILED */
        private String result;
        private BigDecimal amount;
        /** 新建的凭证号 */
        private String voucherDocNo;
        private String reason;
        /** 跨期落账的原期间（如 2026-12）；null 表示按原业务日期落账（M133） */
        private String carriedFrom;
        /** 跨期后实际落账的期间（如 2027-01）；null 同上 */
        private String carriedTo;
    }
}
