package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 记账范围自检结果（M56）：回答「这段时间里都发生过哪些流水类型、各自该不该记账」。
 *
 * <p>这是<b>机制</b>不是报表：新增移动类型时若忘了登记，{@code unknownTypes} 会立刻点出来，
 * 不必等到真机对账时才发现（AGENTS.md 坑 39/40/47 三次都是这么发现的）。
 */
@Data
public class TransScopeResponse {

    private LocalDate from;
    private LocalDate to;
    /** 传了仓库过滤时非空 */
    private Long warehouseId;

    private List<TransScopeRow> rows;

    private BigDecimal bookedAmount;
    private BigDecimal neutralAmount;
    private BigDecimal unbookedAmount;

    /** 尚未登记记账口径的类型码（已按 UNBOOKED 处理，但必须让人看见） */
    private List<String> unknownTypes;

    /**
     * 中性流水净额：全仓口径下应恒为 0。
     *
     * <p><b>带仓库过滤时为 null</b>——调拨的一对腿分属两个仓库，过滤后每侧单独看不可能是 0，
     * 给出一个会被误读的数字比不给更糟（设计 D6）。
     */
    private BigDecimal neutralNetCheck;

    private String note;
}
