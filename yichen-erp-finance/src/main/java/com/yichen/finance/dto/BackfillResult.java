package com.yichen.finance.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 历史补账结果（核销补账 M37 / 生产流水补账 M41 共用）
 * <p>补账接口逐条记账，单条失败不影响其余；已关账期间单独计数不计为失败
 * （见 docs/settlement-voucher-design.md §C5、docs/production-cost-voucher-design.md §5.6）
 */
@Data
public class BackfillResult {
    /** 扫描到的待补账记录数 */
    private int total;
    /** 本次补账成功条数 */
    private int posted;
    /** 已有凭证、跳过条数 */
    private int existed;
    /** 业务日期落在已关账期间、跳过条数（需先反关账再重跑） */
    private int skippedPeriodClosed;
    /**
     * 金额为 0、没有分录可写而跳过的条数（M41）。
     * <p>必须单列：这类记录不会有凭证，如果算进 {@code posted}，
     * 每跑一次补账都会显示「又补了 3 条」，看起来像重复记账。
     */
    private int skippedZeroAmount;
    /** 其他失败条数 */
    private int failed;
    /** 失败明细：「记录标识 原因」 */
    private List<String> messages = new ArrayList<>();
}
