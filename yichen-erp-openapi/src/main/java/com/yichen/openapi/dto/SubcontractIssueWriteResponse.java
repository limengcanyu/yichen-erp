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
    private List<ComponentPending> componentPending = new ArrayList<>();
    private boolean idempotent;

    @Data
    public static class ComponentPending {
        private Long materialId;
        private Integer lineNo;
        private BigDecimal requiredQty;
        private BigDecimal issuedQty;
        private BigDecimal pendingQty;
    }
}
