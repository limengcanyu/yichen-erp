package com.yichen.inventory.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * 制造费用分配批次（M59-B）：一个期间只允许一次 {@code APPLIED}（设计 D18），
 * 再分必须先反分配——多次累加会让 5101 余额与分配总额越走越远，也说不清「哪次分的」。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("inv_overhead_allocation")
public class InvOverheadAllocation extends BaseEntity {
    private String period;
    private Long collectId;
    /** MATERIAL / QTY / LABOR_MINUTES */
    private String baseType;
    private BigDecimal baseTotal;
    private BigDecimal totalAmount;
    private Integer excludedCount;
    private BigDecimal excludedAmount;
    private String voucherNo;
    private Long voucherId;
}
