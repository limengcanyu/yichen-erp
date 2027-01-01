package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 销售毛利分析响应（M140，设计见 {@code docs/sales-gross-margin-design.md}）。
 *
 * <p>合计口径：{@code totalRevenue/totalCost/totalGrossAmount} 是**本次查询全量**（不受维度行的展示顺序影响），
 * 维度行之和必然等于合计——这与 M50 账龄表「合计跟筛选」并不冲突：这里的筛选（日期区间）决定的是
 * 「哪些业务计入」，而维度切换只是换个切法，切法不该改变总数（坑 41/64 的分界点）。</p>
 */
@Data
public class SalesGrossMarginResponse {

    private LocalDate from;
    private LocalDate to;
    /** CUSTOMER / MATERIAL / SALESMAN / PRICE_SOURCE */
    private String dimension;
    private String keyword;

    private List<SalesGrossMarginRow> rows = new ArrayList<>();

    private Integer lineCount;
    private BigDecimal totalQty;
    private BigDecimal totalRevenue;
    private BigDecimal totalCost;
    private BigDecimal totalGrossAmount;
    /** 合计毛利率（%），分母 ≤ 0 时 null */
    private BigDecimal totalGrossMarginRate;

    /** 缺成本：行数 / 收入 / 按 0 成本少记的成本额（= 这些行的收入，因为成本被当成 0） */
    private Integer costMissingLines;
    private BigDecimal costMissingRevenue;
    /** 业务员未分派（应收 salesman_id 为 NULL，含 0 元出库与 V80 之前的历史行） */
    private Integer unassignedLines;
    private BigDecimal unassignedRevenue;
    /** 收入为 0 的行（赠品/零价） */
    private Integer zeroRevenueLines;

    /** 取数行数超过上限时截断：页面必须提示用户缩小日期区间，否则数字看起来像对的却是半份 */
    private Boolean truncated;
    /** 进入聚合前的明细行数（截断前） */
    private Integer scannedLines;
}
