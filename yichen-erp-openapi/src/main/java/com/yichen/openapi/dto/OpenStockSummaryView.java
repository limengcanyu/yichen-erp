package com.yichen.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 按物料汇总的库存（M24-B）：MRP 净需求抵减的第一来源。
 *
 * <p>跨仓跨批汇总，只回有台账行的物料——<b>没返回 = 结存 0</b>，这是库存的业务语义，不是「数据缺失」。
 * 质检与冻结单独给出，页面可解释「仓里有货但都在质检/冻结」。
 */
@Data
public class OpenStockSummaryView {

    private Long materialId;

    /** 非限制可用量（SAP LABST）：所有仓库所有批次 quantity 之和，不扣 locked_qty，与库存台账「可用量」同口径 */
    private BigDecimal availableQty = BigDecimal.ZERO;

    /** 质检库存（SAP INSME）：不算可用 */
    private BigDecimal qcQty = BigDecimal.ZERO;

    /** 冻结库存（SAP SPEME）：不算可用 */
    private BigDecimal blockedQty = BigDecimal.ZERO;
}
