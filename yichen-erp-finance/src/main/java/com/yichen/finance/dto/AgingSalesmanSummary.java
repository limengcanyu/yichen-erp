package com.yichen.finance.dto;

import lombok.Data;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 按业务员的应收账龄（M84）。
 *
 * <p>只支持应收（应付没有「采购员」主数据，见设计 §2 非目标）。
 * <p>{@code Σ(rows.outstanding)} 必须与同 asOf/basis 下按往来单位的合计逐分相等——
 * 两条路共用同一份「未结金额」算法，只有在取数口分叉时才会对不上。
 */
@Data
public class AgingSalesmanSummary {

    private LocalDate asOf;
    /** 账龄基准：BIZ_DATE / DUE_DATE */
    private String basis;
    /** 恒 RECEIVABLE（保留字段与按单位口径对齐） */
    private String type;

    /** 未结合计降序 → 最长逾期降序 → 姓名升序 → 未分派最后 */
    private List<AgingSalesmanRow> rows = new ArrayList<>();
    private AgingSalesmanTotal total = new AgingSalesmanTotal();

    /** 业务员超过 200 个时被截断（{@code total} 仍是全量） */
    private boolean truncated;
}
