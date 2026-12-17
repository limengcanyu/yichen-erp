package com.yichen.inventory.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 批次追溯视图（对标 SAP 批次使用清单 / Odoo traceability）
 *
 * <p>数据只来自 inv_transaction：inventory 不 join 采购/销售（模块间不反向依赖），
 * 返回 bizType + bizNo 让前端按类型跳转对应单据列表。
 */
@Data
public class BatchTraceView {

    private Long batchId;
    private String batchNo;
    private Long materialId;
    private String materialCode;
    private String materialName;
    private String unit;
    private LocalDate productionDate;
    private LocalDate expiryDate;
    private String supplierBatchNo;
    private String status;
    private String inspectionStatus;
    private String sourceType;
    private String sourceDocNo;
    /** 当前结存（跨仓，全部状态合计） */
    private BigDecimal balanceQty = BigDecimal.ZERO;

    private List<Line> inbound;
    private List<Line> outbound;

    @Data
    public static class Line {
        private LocalDateTime transTime;
        private String transType;
        /** 业务类型与单号：前端据此跳采购入库 / 销售出库 / 状态转移列表 */
        private String bizType;
        private String bizNo;
        private Long warehouseId;
        /** 入库为正、出库为负（与流水同号）+ 绝对值数量方便表格展示 */
        private BigDecimal qty;
        private BigDecimal absQty;
        private BigDecimal unitCost;
        private BigDecimal amount;
        private String qualityStatus;
        private String stockStatus;
        private String remark;
    }
}
