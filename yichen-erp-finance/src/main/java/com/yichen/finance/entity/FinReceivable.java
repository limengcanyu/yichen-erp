package com.yichen.finance.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 应收账款：销售出库审核时按收入金额生成，可部分/全额核销
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("fin_receivable")
public class FinReceivable extends BaseEntity {
    private Long customerId;
    private String bizType;
    private Long bizId;
    private String bizNo;
    private BigDecimal amount;
    private BigDecimal settledAmount;
    private BigDecimal invoicedAmount;
    private LocalDate dueDate;

    /**
     * 业务单据日期（销售出库日，M50/V58）。
     * <p>账龄分档的唯一依据，<b>不是审核时刻</b>（created_time）——两者可能差一个月。
     * 历史行为 NULL 时查询侧回退 created_time::date。
     */
    private LocalDate bizDate;
}
