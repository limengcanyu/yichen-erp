package com.yichen.report.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 结算体检（M62）：三项单笔异常，替代「合计对账」（见设计 §8-Q5）。
 *
 * <p>两侧金额都是同一事务写入的，合计恒等没有任何诊断价值；能查出问题的只有单笔：
 * ① 有加工费没挂应付　② 应付指向的收货单不存在　③ 应付金额与加工费不等
 * ④（M63）应付上的已开票金额与发票净额不等——两个口径（当前值 vs 流水重放）的不一致。
 *
 * <p>命中不是「系统坏了」，是「这笔账要人看」——页面给黄色提示条 + 单号，不给红色告警（同坑 73）。
 */
@Data
public class SubcontractSettlementCheck {

    private boolean healthy = true;

    private int receiptWithoutPayableCount;
    private List<String> receiptWithoutPayable = new ArrayList<>();

    private int payableWithoutReceiptCount;
    private List<String> payableWithoutReceipt = new ArrayList<>();

    private int amountMismatchCount;
    private List<String> amountMismatch = new ArrayList<>();

    /** ④ 应付 invoiced_amount 与发票表净额不等（M63） */
    private int invoicedMismatchCount;
    private List<String> invoicedMismatch = new ArrayList<>();
}
