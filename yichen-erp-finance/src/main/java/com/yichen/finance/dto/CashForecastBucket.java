package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 资金计划的一个时间桶（M143，设计见 {@code docs/cash-forecast-design.md}）。
 *
 * <p>桶边界含上界：{@code asOf+7} 落 0~7 天、{@code asOf+14} 落 8~14 天。{@code NO_DUE}（无到期日）
 * 单列且 {@code included=false}，不参与任何累计（D2）。
 */
@Data
public class CashForecastBucket {

    /** 桶键：OVERDUE / D0_7 / D8_14 / D15_30 / D31_60 / D61_90 / D90P / NO_DUE */
    private String bucketKey;
    /** 中文名，页面直接用（不写死在前端） */
    private String bucketLabel;
    /** 桶内预计现金流入（未结应收 + 未动作应收票据） */
    private BigDecimal inflow = BigDecimal.ZERO;
    /** 桶内预计现金流出（未结应付 + 已开未兑付应付票据） */
    private BigDecimal outflow = BigDecimal.ZERO;
    /** 净额 = 流入 − 流出 */
    private BigDecimal net = BigDecimal.ZERO;
    /** 累计头寸 = 起点余额 + Σ 已计入桶的净额；included=false 时为 null */
    private BigDecimal position;
    /** 流入笔数 / 流出笔数 */
    private int countIn;
    private int countOut;
    /** 是否计入累计头寸（NO_DUE 与「排除逾期」时的 OVERDUE 为 false，桶仍展示金额） */
    private boolean included = true;
    /** 桶内最早到期日，用于定位「哪天开始缺钱」 */
    private LocalDate firstDueDate;
}
