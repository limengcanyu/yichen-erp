package com.yichen.finance.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 应付账款：采购入库审核时按入库金额生成
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("fin_payable")
public class FinPayable extends BaseEntity {
    private Long supplierId;
    private String bizType;
    private Long bizId;
    private String bizNo;
    private BigDecimal amount;
    private BigDecimal settledAmount;
    private BigDecimal invoicedAmount;
    private LocalDate dueDate;
}
