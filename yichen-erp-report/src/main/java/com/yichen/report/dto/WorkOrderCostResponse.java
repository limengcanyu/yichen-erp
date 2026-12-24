package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/** 工单成本表响应（M59-A）。合计是「当前筛选结果」的合计，与 M50 账龄同口径（坑 64）。 */
@Data
public class WorkOrderCostResponse {
    private String period;
    private long total;
    private int pageNum;
    private int pageSize;
    private List<WorkOrderCostRow> records;
    private Summary summary;

    @Data
    public static class Summary {
        private int workOrderCount;
        private BigDecimal quantity;
        private BigDecimal materialCost;
        private BigDecimal laborCost;
        private BigDecimal overheadCost;
        private BigDecimal adjustAmount;
        private BigDecimal actualCost;
        private BigDecimal returnAmount;
        private int abnormalCount;
    }
}
