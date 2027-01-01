package com.yichen.sales.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 履约维度聚合行（M141）。
 *
 * <p>按客户 / 物料 / 业务员三个维度之一归并同一批承诺行。**合计恒等于总览的对应字段**：
 * 各维度的 {@code closedLines} 之和 = 总览 {@code closedLines}，漏掉 {@code __NULL__} 组会立刻不等。
 */
@Data
public class PromiseBasisRow {

    /** 维度键：客户 id / 物料 id / 业务员 id，空值为 {@code __NULL__} */
    private String dimKey;
    private String dimCode;
    /** 展示名；空值为「未指定客户」/「未指派业务员」 */
    private String dimName;

    /** 本维度在区间内的行数（含已结案、未结案、无出库日异常三类） */
    private int lines;
    /** 已结案（达成率分母） */
    private int closedLines;
    private int onTimeLines;
    private int lateLines;
    /** 达成率 = onTime / closed，4 位小数；分母 0 时为 null */
    private BigDecimal attainmentRate;
    /** 逾期行平均延迟天数，1 位小数；无逾期为 null */
    private BigDecimal avgLateDays;
    /** 未结案且基准日已过 */
    private int openOverdueLines;
    /** 未结案且基准日在临期窗口内 */
    private int openDueSoonLines;
}
