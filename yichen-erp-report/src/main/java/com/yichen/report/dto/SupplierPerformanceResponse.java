package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 供应商绩效评分卡响应（M137）。
 *
 * <p>汇总行（`summary*`）与表格是<b>同一口径的全量</b>：这里的合计回答「我这段期间一共向这些供应商买了多少、
 * 迟到了多少」，与筛选无关——与 M50 账龄表的「合计跟筛选」刻意相反（坑 64）。</p>
 */
@Data
public class SupplierPerformanceResponse {

    private LocalDate from;
    private LocalDate to;
    /** 统计天数，页面用来写「近 N 天」 */
    private Integer days;

    private List<SupplierPerformanceRow> rows = new ArrayList<>();

    /** 参与统计的供应商数 */
    private Integer supplierCount;
    private BigDecimal totalReceiptAmount;
    private BigDecimal totalReturnAmount;
    /** 全体准时率（所有供应商合并后按行算，不是各行准时率的平均） */
    private BigDecimal overallOnTimeRate;
    /** 全体退货率（合并口径） */
    private BigDecimal overallReturnRate;
    /** 未填交期的行数合计：页面提示「去补交期」 */
    private Integer totalNoDueRows;
    /** 至今未收的行数合计 */
    private Integer totalOpenRows;
    /** 样本不足的供应商数 */
    private Integer sampleWarningCount;
}
