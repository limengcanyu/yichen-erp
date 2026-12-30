package com.yichen.inventory.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * 5002 余额分解（M127，设计 §4 D1）。
 *
 * <p>为什么要有它：{@code CostVarianceCloseService#close} 直接拿账面余额按批次摊回存货，
 * 而账面余额可能含「重估凭证多记 / 完工未拆行 / 口径订正」三块**非真实差异**。真机 2026-12 的
 * 账面余额 −195.5087 里就含 −1,095.1853 这种钱，直接结转会冲减存货 146.35 + 销售成本 49.16，
 * 方向还与「该摊进成本」相反。
 *
 * <p><b>硬约束</b>：{@code idealBalance + Σitems.amount == balance}（容差 0.005）。
 * 不等就是分解漏了一类，测试要红——与 M126 的 {@code residual} 同一条纪律，
 * 且不许把差额倒挤成「其他」（那把校验目标当成了输入，AGENTS.md 坑 73 / 220）。
 */
@Data
public class CostVarianceBalanceBreakdownView {

    /** 账面余额（借方为正、贷方为负）：结转账面直接拿它摊批次 */
    private BigDecimal balance;

    /** 理想余额：完工按分项拆行、重估按流水记账时 5002 应留存的量（借方为正） */
    private BigDecimal idealBalance;

    /** {@code balance − idealBalance}：几何上等于 {@code Σitems.amount}，负数表示余额比理想更贷 */
    private BigDecimal contaminatedAmount;

    /** {@code contaminatedAmount − Σitems.amount}：非 0 说明 5002 上还有本口径未覆盖的凭证类型（诊断信号，不许倒挤抹平） */
    private BigDecimal unexplainedAmount;

    /** {@code |contaminatedAmount| < 0.005 且 unexplained == 0} */
    private Boolean clean;

    private List<CostVarianceBalanceItemView> items = new ArrayList<>();
}
