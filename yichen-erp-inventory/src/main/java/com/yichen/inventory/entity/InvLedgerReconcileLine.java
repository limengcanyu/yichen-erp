package com.yichen.inventory.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 台账核对明细（M88）：一个 (物料, 仓库, 批次) 一行；{@code BOTH} 落库时拆成
 * {@code QTY_ONLY} + {@code AMOUNT_ONLY} 两行（设计 D6）——数量差与金额差经济含义不同
 * （实物盘亏 vs 成本口径），拆开才能分别审、分别修、分别跳过。
 *
 * <p>{@code diffType} 只有五种，永远不会出现 {@code BOTH}。三类不可修：
 * {@code STATUS_MISMATCH}（状态错位）、{@code ORPHAN_STOCK}（台账有行零流水）、
 * {@code MISSING_STOCK}（流水有台账无行）——都只报告，理由见设计 D5b / D8 / D11。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("inv_ledger_reconcile_line")
public class InvLedgerReconcileLine extends BaseEntity {
    private Long reconcileId;
    private Integer lineNo;
    private Long materialId;
    private String materialCode;
    private String materialName;
    private Long warehouseId;
    private String warehouseName;
    private String batchNo;

    /** 台账 quantity（↔ 回放 UNRESTRICTED） */
    private BigDecimal stockQty;
    /** 台账 qc_qty（↔ 回放 QC） */
    private BigDecimal stockQcQty;
    /** 台账 blocked_qty（↔ 回放 BLOCKED） */
    private BigDecimal stockBlockedQty;
    private BigDecimal replayQty;
    private BigDecimal replayQcQty;
    private BigDecimal replayBlockedQty;
    /** 总量差 = 台账总量 − 回放总量 */
    private BigDecimal qtyDiff;

    private BigDecimal stockPrice;
    private BigDecimal stockAmount;
    private BigDecimal replayAmount;
    /** 回放 − 台账：正数表示台账金额偏低 */
    private BigDecimal amountDiff;

    private String diffType;
    private Boolean fixable;

    /** 改前 inv_stock.updated_time（D13 乐观校验） */
    private LocalDateTime stockUpdatedTime;
    private BigDecimal oldQty;
    private BigDecimal newQty;
    private BigDecimal oldPrice;
    private BigDecimal newPrice;
}
