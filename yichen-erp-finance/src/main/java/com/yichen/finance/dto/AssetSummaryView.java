package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/**
 * 固定资产台账汇总（M39）：总额 + 按类别 + 按部门。
 * <p>只统计 status = IN_USE 的资产——已处置的资产在报表上已清账，不该再进台账汇总。
 */
@Data
public class AssetSummaryView {
    private int assetCount;
    private BigDecimal totalOriginalValue;
    private BigDecimal totalAccumulated;
    private BigDecimal totalNetBookValue;
    private List<SummaryRow> byCategory;
    private List<SummaryRow> byDept;

    @Data
    public static class SummaryRow {
        /** 类别代码或部门名 */
        private String key;
        /** 展示名（类别的中文名由前端映射，这里给代码；部门直接给名称） */
        private String name;
        private int count;
        private BigDecimal originalValue;
        private BigDecimal accumulated;
        private BigDecimal netBookValue;
    }
}
