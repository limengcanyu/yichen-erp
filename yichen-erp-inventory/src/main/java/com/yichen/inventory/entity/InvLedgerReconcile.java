package com.yichen.inventory.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 库存台账核对单（M88）：一次「台账 vs 流水回放 vs 总账」比对的快照。
 *
 * <p>核心口径（设计 §0 / D7）：本组件**只纠正 inv_stock**，不出凭证、不动 1405、不改 inv_transaction。
 * 凭证的唯一来源是流水（{@code BOOKED_TRANS_TYPES} 的每一笔都已记账），{@code inv_stock} 是它的物化缓存；
 * 给「从未记账的台账差额」补凭证等于重复记账。
 *
 * <p>{@code diffReplayGl}（回放 vs 总账）**只展示不修**：那属于「有流水没记账」，是 M56 记账范围自检
 * 与 M41/M42 补账的领域（D16）。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("inv_ledger_reconcile")
public class InvLedgerReconcile extends BaseEntity {
    /** 核对截止 = 执行时刻（不接受历史时点：inv_stock 只有当前值） */
    private LocalDateTime asOf;
    /** Σ 台账金额 = Σ(quantity+qc_qty+blocked_qty) × cost_price */
    private BigDecimal totalStockAmount;
    /** Σ 流水回放金额 = Σ SIGNED_AMOUNT */
    private BigDecimal totalReplayAmount;
    /** 1403 + 1405 借方净额 */
    private BigDecimal totalGlAmount;
    /** 台账 − 回放 */
    private BigDecimal diffStockReplay;
    /** 回放 − 总账（本组件不修） */
    private BigDecimal diffReplayGl;
    /** 台账 − 总账 */
    private BigDecimal diffStockGl;
    private Integer lineCount;
    private Integer fixableCount;
    private Integer unfixableCount;
}
