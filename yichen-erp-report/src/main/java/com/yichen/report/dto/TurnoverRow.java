package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 单物料库存周转指标 */
@Data
public class TurnoverRow {
    private Long materialId;
    private String materialCode;
    private String materialName;
    private String unit;
    private BigDecimal outboundQty;
    private BigDecimal outboundCost;
    private BigDecimal stockQty;
    private BigDecimal stockValue;
    /** 期间内按日结快照均值计算的平均库存金额；无快照时等于 stockValue */
    private BigDecimal avgStockValue;
    /** 期间出库成本 / 平均库存金额；库存为 0 时为空 */
    private BigDecimal turnoverRate;
    /** 期间天数 / 周转率；无法计算时为空 */
    private BigDecimal turnoverDays;
    /** 平均库存是否来自真实日结快照（false=回退到当前库存近似） */
    private boolean snapshotBased;
}
