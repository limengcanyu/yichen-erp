package com.yichen.purchase.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 委外发料单视图（M124）：头 + 行级成本。
 *
 * <p>存在的理由：MES 发料是「一张 MES 领料单 → 一张 ERP 发料单」多次发生，
 * 而 MES 在发料时刻拿不到行成本（M119 只回整单合计），只能等回执或事后按单号回填。
 * 这里把 {@code pur_subcontract_issue_item} 已存的 {@code cost_amount / unit_cost} 原样暴露，
 * MES 无需分摊、无尾差。</p>
 */
@Data
public class SubcontractIssueView {

    private Long id;
    private String docNo;
    /** 对方系统单号（M124）：MES 领料单号；M124 之前的老单为空 */
    private String externalNo;
    private LocalDate issueDate;
    private String status;
    private BigDecimal totalCostAmount;
    private String voucherNo;
    private List<Line> lines = new ArrayList<>();

    @Data
    public static class Line {
        /** ERP 发料行号，按请求顺序 1..N（M124 的 MES 侧按此顺序对齐） */
        private Integer lineNo;
        private Long componentId;
        private Long materialId;
        private String materialCode;
        private BigDecimal quantity;
        private BigDecimal costAmount;
        private BigDecimal unitCost;
        private String batchNo;
    }
}
