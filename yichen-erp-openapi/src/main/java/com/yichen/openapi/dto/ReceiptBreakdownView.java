package com.yichen.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 完工入库的分项完整性（M125）：让 MES 知道「哪些工单的入库流水还没拆出材料/人工/费用」。
 *
 * <p>为什么不让 MES 自己判断：分项是 ERP 流水上的状态，MES 只有金额口径的
 * {@code finished_cost_amount}，用它决定「要不要重估」会漏掉「金额对了但分项空」这批
 * （真机 64/71 笔就是这种形态）。
 *
 * <p>只读、不产生任何账务影响；口径与生产成本报表的 {@code RECEIPT_UNSPLIT} 一致
 * （三列全 NULL 才计为未拆）。
 */
@Data
public class ReceiptBreakdownView {

    /** 工单号（= inv_transaction.biz_no，biz_type=MES_WORK_ORDER） */
    private String workOrderNo;

    /** 该工单的完工入库流水行数（逐件/分批入库会有多行） */
    private long receiptCount;

    /** 未拆分项的行数（material/labor/overhead 三列全 NULL） */
    private long unsplitCount;

    /** 未拆部分的成本金额（Σ unsplit 行的 cost_amount） */
    private BigDecimal unsplitAmount;

    /** 该工单全部完工入库的成本金额（Σ 所有行的 cost_amount） */
    private BigDecimal receiptAmount;
}
