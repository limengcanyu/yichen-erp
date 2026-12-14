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
    /** 期间出库成本 / 当前库存金额；库存为 0 时为空 */
    private BigDecimal turnoverRate;
    /** 期间天数 / 周转率；无法计算时为空 */
    private BigDecimal turnoverDays;
}
