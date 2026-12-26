package com.yichen.inventory.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 台账核对单视图（M88）。
 *
 * <p>三个合计与两两差异的语义（设计 §4 D4 / D16）：
 * <ul>
 *   <li>{@code diffStockReplay}：台账 − 回放——本组件纠正后应为 0；</li>
 *   <li>{@code diffReplayGl}：回放 − 总账——<b>本组件不修</b>，属「有流水没记账」，走 M56 自检 / M41-M42 补账；</li>
 *   <li>{@code diffStockGl}：台账 − 总账——纠正后会从 {@code diffStockGl} 收窄到 {@code diffReplayGl}。</li>
 * </ul>
 */
@Data
public class LedgerReconcileView {
    private Long id;
    private String docNo;
    private String status;
    private LocalDateTime asOf;
    private BigDecimal totalStockAmount;
    private BigDecimal totalReplayAmount;
    private BigDecimal totalGlAmount;
    private BigDecimal diffStockReplay;
    private BigDecimal diffReplayGl;
    private BigDecimal diffStockGl;
    private Integer lineCount;
    private Integer fixableCount;
    private Integer unfixableCount;
    /** 总账金额是否取到（财务模块未启用 / 无实现时为 false，此时 totalGlAmount = 0） */
    private Boolean glAvailable;
    /** 实时复算的「台账 − 回放」（纠正后应为 0；核对单落盘时的值见 {@link #diffStockReplay}） */
    private BigDecimal afterDiffStockReplay;
    /** 实时复算的剩余差异行数（纠正后应为 0） */
    private Integer afterLineCount;
    private String remark;
    private List<LedgerReconcileLineView> lines = new ArrayList<>();
}
