package com.yichen.inventory.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 某业务单据实际动到的批次（M44 销售退货按原批次回冲用）
 *
 * <p>出库流水的 {@code quantity} 是负数（正入负出），这里统一转成<b>正数出库量</b>，
 * 调用方不需要再判符号。</p>
 */
@Data
public class BatchOutflow {

    private String batchNo;
    /** 该批出库数量（正数） */
    private BigDecimal quantity;
    /** 该批出库成本金额（正数） */
    private BigDecimal costAmount;
}
