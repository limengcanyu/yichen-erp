package com.yichen.inventory.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * 重估补账动作的结果（M129）。
 *
 * <p>两个动作都是「逐单执行、能补的补、补不了的记原因」，所以必须给逐单清单——
 * 只回一个总数，运维看不出是哪张单没补上（M107 起统一的补账返回形状）。
 */
@Data
public class RevaluationRepairResult {

    private String period;
    /** 本次实际写入的条数/张数 */
    private int repaired;
    /** 幂等跳过（之前已补过） */
    private int skipped;
    /** 金额为 0 而跳过（0 金额不该产生流水/凭证，坑 45） */
    private int skippedZeroAmount;
    /** 执行后仍失败或被拒的（期间已关账等） */
    private int failed;
    /** 本次补记金额合计 */
    private BigDecimal repairedAmount = BigDecimal.ZERO;

    private String message;

    private List<Item> items = new ArrayList<>();

    @Data
    public static class Item {
        private String docNo;
        /** FLOW_REALIZED / VOUCHER / COUNTER_SUBJECT_FIX */
        private String action;
        /** CREATED / SKIPPED_EXISTS / SKIPPED_ZERO / FAILED */
        private String result;
        private BigDecimal amount = BigDecimal.ZERO;
        private String voucherDocNo;
        private String reason;
    }
}
