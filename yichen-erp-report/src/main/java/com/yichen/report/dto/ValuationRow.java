package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 结存估值表的一行：物料 × 仓库 × 批次 的结存数量（三状态分列）与金额。
 *
 * <p>数量与金额来自库存流水回放（不读 inv_stock 实时表），因此支持任意 asOf；实时台账只用于对账。
 */
@Data
public class ValuationRow {

    private Long materialId;
    private String materialCode;
    private String materialName;
    private String spec;
    private String unit;
    private String category;

    private Long warehouseId;
    private String warehouseCode;
    private String warehouseName;

    private String batchNo;

    /** 非限制使用库存 */
    private BigDecimal qty;
    /** 质检库存 */
    private BigDecimal qcQty;
    /** 冻结库存 */
    private BigDecimal blockedQty;
    /** 三状态合计 */
    private BigDecimal totalQty;

    /** 成本单价 = amount / totalQty */
    private BigDecimal unitCost;

    /** 结存金额 */
    private BigDecimal amount;
}
