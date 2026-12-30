package com.yichen.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * 委外退料回执（M121）：退货单号、退回成本、以及退后每行的组件状态。
 *
 * <p>金额与库存都是 ERP 权威计算的，MES 只做镜像展示。{@code components} 回的是<b>退货后</b>的状态，
 * 便于 MES 一次把台账与页面「已退/可退」刷到最新，不必再发一次查询。</p>
 */
@Data
public class SubcontractReturnWriteResponse {

    private String bizNo;
    private String externalNo;
    private String returnNo;
    private Integer postedLines;
    /** 退回仓库的组件成本合计（= 借 1405 / 贷 1408 的金额） */
    private BigDecimal totalCostAmount;
    private List<ComponentState> components = new ArrayList<>();
    /** 本次退货明细（M121）：MES 的成本台账按领料行记，必须按行拿到成本，不能只给合计 */
    private List<ReturnLine> lines = new ArrayList<>();
    private boolean idempotent;

    @Data
    public static class ReturnLine {
        private Integer lineNo;
        private Long materialId;
        private BigDecimal quantity;
        private BigDecimal costAmount;
        private BigDecimal unitCost;
    }

    @Data
    public static class ComponentState {
        private Long materialId;
        private String materialCode;
        private BigDecimal issuedQty;
        private BigDecimal returnedQty;
        private BigDecimal returnableQty;
    }
}
