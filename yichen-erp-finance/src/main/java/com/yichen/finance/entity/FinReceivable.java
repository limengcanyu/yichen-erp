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

    /**
     * 不含税金额（M145）：与 {@code amount}（含税合计）并存。
     * <p>{@code amount} 的语义一分不改——账龄、信用敞口、资金计划、结算全读它；
     * 本列只供分析与报表（毛利收入侧取它）。</p>
     */
    private BigDecimal netAmount;

    /** 税额（M145）：{@code net_amount + tax_amount = amount}，退货冲减时两列必须同步回减 */
    private BigDecimal taxAmount;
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

    // ---------------- 展示字段：催收概况（M85，列表回填不落库，见 CollectionLogService#fillCollectionSummary）----------------

    /** 催收次数（含无承诺的记录）；0 表示从未催过 */
    @com.baomidou.mybatisplus.annotation.TableField(exist = false)
    private Integer collectCount;

    /** 最近一次催收日期 */
    @com.baomidou.mybatisplus.annotation.TableField(exist = false)
    private LocalDate lastCollectDate;

    /** 当前承诺（最新一条带承诺的记录）的承诺日与金额 */
    @com.baomidou.mybatisplus.annotation.TableField(exist = false)
    private LocalDate promiseDate;

    @com.baomidou.mybatisplus.annotation.TableField(exist = false)
    private BigDecimal promiseAmount;

    /**
     * 当前承诺状态 NONE / PENDING / KEPT / BROKEN —— <b>读的时候算出来的</b>，不是表里的列。
     * <p>所以它随时会变：承诺日收到钱就是 KEPT，那笔核销作废又退回 BROKEN。
     */
    @com.baomidou.mybatisplus.annotation.TableField(exist = false)
    private String promiseStatus;

    /**
     * 天数：PENDING 时 = 距承诺日还有几天（今天到期为 0）；BROKEN 时 = 已超承诺日几天；其余为 null。
     * <p>台账的「催收」列要显示「剩 2 天 / 超 3 天」，没有它前端只能退回模糊文案。
     */
    @com.baomidou.mybatisplus.annotation.TableField(exist = false)
    private Integer promiseDays;
}
