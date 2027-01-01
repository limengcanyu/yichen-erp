package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 资金计划视图（M143）：未来现金头寸预测。
 *
 * <p>只覆盖「已成立的债权债务」（未结应收/应付 + 未动作票据），工资、房租、税金等未开单支出不在内（D8）。
 */
@Data
public class CashForecastView {

    /** 预测基准日 */
    private LocalDate asOf;
    /** 明细展开的到期日范围（天），只影响 {@code items}，汇总永远是全量（坑 41） */
    private int days = 90;
    /** 起点余额 = 现金及银行存款科目余额之和（D1，走总账不读银行对账单） */
    private BigDecimal openingCash = BigDecimal.ZERO;
    /** 起点余额的科目构成（1001/1002/1012…），供页面核对 */
    private List<CashAccountRow> accounts = new ArrayList<>();
    /** 七个时间桶 + NO_DUE，顺序固定 */
    private List<CashForecastBucket> buckets = new ArrayList<>();
    /** 累计头寸为负的桶（含缺口金额与最早日期，D10） */
    private List<CashGap> gaps = new ArrayList<>();
    /** 已预付未核销：钱已付出，不进未来流出，只做风险提示（D7） */
    private BigDecimal prepaidOpen = BigDecimal.ZERO;
    private int prepaidCount;
    /** 逐笔明细（受 days 与 2000 条上限约束） */
    private List<CashForecastItem> items = new ArrayList<>();
    /** 明细被截断（超出 days 范围或 2000 条）；汇总不受影响 */
    private boolean truncated;
    /** 全量汇总：流入 / 流出 / 净额 / 期末头寸（不含 NO_DUE，逾期按 includeOverdue 口径） */
    private BigDecimal inflowTotal = BigDecimal.ZERO;
    private BigDecimal outflowTotal = BigDecimal.ZERO;
    private BigDecimal netTotal = BigDecimal.ZERO;
    private BigDecimal positionEnd = BigDecimal.ZERO;
    /** 无到期日的应收/应付金额与笔数（单列，不排期） */
    private BigDecimal noDueInflow = BigDecimal.ZERO;
    private BigDecimal noDueOutflow = BigDecimal.ZERO;
    private int noDueCount;
    /** 口径说明与风险提示（后端拼好，前端不再自己造文案） */
    private List<String> notes = new ArrayList<>();

    /** 一个现金科目的余额构成 */
    @Data
    public static class CashAccountRow {
        private String code;
        private String name;
        private BigDecimal balance = BigDecimal.ZERO;
    }

    /** 缺口：某个桶的累计头寸为负 */
    @Data
    public static class CashGap {
        private String bucketKey;
        private String bucketLabel;
        /** 缺口金额 = |累计头寸| */
        private BigDecimal shortfall = BigDecimal.ZERO;
        /** 该桶内最早到期日 */
        private LocalDate firstDueDate;
    }
}
