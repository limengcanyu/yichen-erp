package com.yichen.finance.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 收款批明细行（M102）：一行 = 一张应收在本批里的收款额。
 *
 * <p>存 {@code unsettledAmount} 快照（建批那一刻的未结额），用于事后核对「当时为什么建议这么多」
 * 与部分收款的可解释性；执行时一律按**当前**未结额重校（并发下别人可能刚核销过这张单）。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("fin_receipt_run_item")
public class FinReceiptRunItem extends BaseEntity {

    private Long runId;
    private Long receivableId;
    private String receivableDocNo;
    private LocalDate dueDate;
    /** 建批时的未结额快照 */
    private BigDecimal unsettledAmount;
    /** 本次收款额（≤ 未结额） */
    private BigDecimal amount;
}
