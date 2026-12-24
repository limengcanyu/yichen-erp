package com.yichen.report.dto;

import lombok.Data;

/**
 * 序列号反查的分项计数（M71）。
 *
 * <p><b>刻意跟着筛选走</b>（与存货估值表「汇总一律全量」相反，坑 41/64 的另一侧）：
 * 这张表回答的是「我现在看到的这批件里，多少还在库、多少已经走了」，
 * 不跟总账对账，所以筛了就只数筛出来的。</p>
 *
 * <p>恒等式：{@code inStock + sold + consumed + disposed + out + unknown == total}。
 * {@code failed} 是<b>另一个轴</b>（检验结论），不参与上面的加总。</p>
 */
@Data
public class SerialSummary {

    private long total;
    private long inStock;
    private long sold;
    private long consumed;
    private long disposed;
    /** 派生状态 SCRAPPED（盘亏 / 其他出库 / 退供应商）；SQL 别名 out_qty，避开 PL/pgSQL 的 out */
    private long out;
    private long unknown;
    /** 检验结论 FAILED 的件数（与状态轴正交） */
    private long failed;
    /** 实际生效的每页条数（越界已 clamp），前端用它回显页码 */
    private int pageSize;
}
