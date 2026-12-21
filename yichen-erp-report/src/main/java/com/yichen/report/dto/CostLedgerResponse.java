package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 成本明细账响应（数量金额式账页）。
 *
 * <p>结构：期初（openingQty / openingAmount）→ 逐笔（lines，每行带结存）→ 期末（closingQty / closingAmount），
 * 再附同维度台账实时结存（stockQty / stockAmount）与两者之差，供对账。
 */
@Data
public class CostLedgerResponse {

    private Long materialId;
    private String materialCode;
    private String materialName;
    private String unit;

    private LocalDate from;
    private LocalDate to;

    private Long warehouseId;
    private String warehouseName;

    /** 不传批次时为 null，表示该物料所有批次合并成一张账页 */
    private String batchNo;

    private BigDecimal openingQty;
    private BigDecimal openingAmount;

    private List<CostLedgerLine> lines;

    private BigDecimal closingQty;
    private BigDecimal closingAmount;

    /** 同维度 inv_stock 实时结存（三状态合计） */
    private BigDecimal stockQty;
    private BigDecimal stockAmount;

    /** closing − stock；不为 0 时说明流水与台账不一致 */
    private BigDecimal qtyDiff;
    private BigDecimal amountDiff;

    /** 本页流水行数 */
    private Integer lineCount;

    /** 环境说明：成本重估行不动物量，只调金额 */
    private String note;
}
