package com.yichen.inventory.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * 5002 余额分解（M127 设计 §4 D1，M128 按可修性分级）。
 *
 * <p>为什么要有它：{@code CostVarianceCloseService#close} 直接拿账面余额按批次摊回存货，
 * 而账面余额可能含「重估凭证多记」这种**账错**。真机 2026-12 的账面余额 −195.5087 里就含
 * −835.3377 这种钱，直接结转会冲减存货，方向还与「该摊进成本」相反。
 *
 * <p><b>M128 改了 clean 的语义</b>：M127 判「余额是否等于理想」，于是「完工未拆行」这种
 * 只影响科目摆放、不影响存货合计的差也把账拦死（真机被拦的 1,095.19 里有 1,095.19 中的
 * 259.85 与 821.71 是同两笔重复计算，见 {@code docs/variance-breakdown-regroup-design.md} §3）。
 * 现在只判「有没有需要先修的账错」，用 {@link #blockingAmount} 表达。
 *
 * <p><b>硬约束</b>：{@code idealBalance + Σitems.amount + unexplainedAmount == balance}（容差 0.005）。
 * 不等就是分解漏了一类，测试要红——与 M126 的 {@code residual} 同一条纪律，
 * 且不许把差额倒挤成「其他」（那把校验目标当成了输入，AGENTS.md 坑 73 / 220）。
 */
@Data
public class CostVarianceBalanceBreakdownView {

    /** 账面余额（借方为正、贷方为负）：结转账面直接拿它摊批次 */
    private BigDecimal balance;

    /** 理想余额：完工按分项拆行、重估按流水记账时 5002 应留存的量（借方为正） */
    private BigDecimal idealBalance;

    /** {@code balance − idealBalance}：几何上等于 {@code Σitems.amount + unexplainedAmount} */
    private BigDecimal contaminatedAmount;

    /** {@code contaminatedAmount − Σitems.amount}：非 0 说明 5002 上还有本口径未覆盖的凭证类型（诊断信号，不许倒挤抹平） */
    private BigDecimal unexplainedAmount;

    /**
     * 需要先修的账错合计（= |FIXABLE 项| + |unexplained|，M128）。
     *
     * <p>它回答「不修就结转会把多少错现金额固化进存货」，也是闸门的唯一判据。
     */
    private BigDecimal blockingAmount;

    /**
     * 口径差合计（= ABSORBED 项之和，M128）。
     *
     * <p>结转会把它一并摊掉——这不是修好它，而是它本来就该被摊掉（M86 §1.3 的数学：工费在
     * 5001/5002 之间怎么摆都改不了存货合计）。
     */
    private BigDecimal absorbedAmount;

    /** {@code blockingAmount < 0.01}：没有需要先修的账错 */
    private Boolean clean;

    private List<CostVarianceBalanceItemView> items = new ArrayList<>();
}
