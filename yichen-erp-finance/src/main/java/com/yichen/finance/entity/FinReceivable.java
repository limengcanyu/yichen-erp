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

    /**
     * 业务员快照（{@code sys_user.id}，M84/V80）：<b>生成应收那一刻定格</b>。
     *
     * <p>账龄表按业务员分组的唯一口径。客户之后改归属业务员不会回溯它——
     * 这笔账当时是谁的责任就是谁的，改主数据不能改写历史。历史行为 {@code NULL} = 未分派。
     */
    private Long salesmanId;

    /** 展示字段：业务员姓名（M84，列表回填不落库） */
    @com.baomidou.mybatisplus.annotation.TableField(exist = false)
    private String salesmanName;
}
