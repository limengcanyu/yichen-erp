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

    /**
     * 不含税金额（M144）：只供税额分析与报表，<b>不参与结算/账龄/资金计划</b>——那些一律用 {@link #amount}。
     * <p>历史行为 NULL（V108 之前无价税分离），读取侧按「税 0、净额 = amount」兜底。</p>
     */
    private BigDecimal netAmount;

    /** 进项税额（M144）：{@code tax = amount − net}；结算与核销不看它 */
    private BigDecimal taxAmount;

    /**
     * 业务单据日期（采购入库日，M50/V58）。
     * <p>账龄分档的唯一依据，<b>不是审核时刻</b>（created_time）。历史行为 NULL 时回退 created_time::date。
     */
    private LocalDate bizDate;
}
