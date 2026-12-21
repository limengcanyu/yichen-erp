package com.yichen.finance.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 历史核销补账结果
 * <p>补账接口逐个核销单记账，单条失败不影响其余；已关账期间单独计数不计为失败
 * （见 docs/settlement-voucher-design.md §C5）
 */
@Data
public class BackfillResult {
    /** 扫描到的核销单数（deleted = false 且 status = NORMAL） */
    private int total;
    /** 本次补账成功条数 */
    private int posted;
    /** 已有凭证、跳过条数 */
    private int existed;
    /** 核销日期落在已关账期间、跳过条数（需先反关账再重跑） */
    private int skippedPeriodClosed;
    /** 其他失败条数 */
    private int failed;
    /** 失败明细：「核销单号 原因」 */
    private List<String> messages = new ArrayList<>();
}
