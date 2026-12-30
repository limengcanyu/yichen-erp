package com.yichen.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/** 开放平台委外发料结果（M119）：本次发料单号 + 各组件的发料后待发量 */
@Data
public class SubcontractIssueWriteResponse {

    private String bizNo;
    private String externalNo;
    /** 委外发料单号（SCL 前缀） */
    private String issueNo;
    private Integer postedLines;
    /** 本次发料的材料成本（ERP 按加权平均结算，等于出库成本） */
    private BigDecimal totalCostAmount;
    /**
     * 行级成本（M124）：MES 按此落领料行成本。
     *
     * <p>M119 只回合计，MES 无法按行写（分摊会有尾差），于是委外发料的 {@code issued_cost_amount}
     * 一直是 0。这里把 {@code pur_subcontract_issue_item.cost_amount / unit_cost} 原样开放，
     * 顺序与请求 {@code lines} 一致（ERP 过账时按请求顺序编 {@code lineNo} 1..N）。</p>
     */
    private List<IssueLine> lines = new ArrayList<>();
    private List<ComponentPending> componentPending = new ArrayList<>();
    private boolean idempotent;

    @Data
    public static class IssueLine {
        /** ERP 发料行号，按请求顺序 1..N */
        private Integer lineNo;
        private Long materialId;
        private BigDecimal quantity;
        private BigDecimal costAmount;
        private BigDecimal unitCost;
        private String batchNo;
    }

    @Data
    public static class ComponentPending {
        private Long materialId;
        private Integer lineNo;
        private BigDecimal requiredQty;
        private BigDecimal issuedQty;
        private BigDecimal pendingQty;
    }
}
