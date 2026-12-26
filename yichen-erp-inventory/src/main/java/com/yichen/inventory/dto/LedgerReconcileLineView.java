package com.yichen.inventory.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 台账核对明细行（M88）。{@code diffType} 只有五种，没有 {@code BOTH}（拆行，设计 D6）。
 */
@Data
public class LedgerReconcileLineView {
    private Long id;
    private Integer lineNo;
    private Long materialId;
    private String materialCode;
    private String materialName;
    private Long warehouseId;
    private String warehouseName;
    private String batchNo;

    private BigDecimal stockQty;
    private BigDecimal stockQcQty;
    private BigDecimal stockBlockedQty;
    private BigDecimal replayQty;
    private BigDecimal replayQcQty;
    private BigDecimal replayBlockedQty;
    /** 总量差 = 台账总量 − 回放总量 */
    private BigDecimal qtyDiff;

    private BigDecimal stockPrice;
    private BigDecimal stockAmount;
    private BigDecimal replayAmount;
    /** 回放 − 台账，正数表示台账金额偏低 */
    private BigDecimal amountDiff;

    /** QTY_ONLY / AMOUNT_ONLY / STATUS_MISMATCH / ORPHAN_STOCK / MISSING_STOCK */
    private String diffType;
    private Boolean fixable;
    /** PENDING / FIXED / SKIPPED */
    private String status;
    private BigDecimal oldQty;
    private BigDecimal newQty;
    private BigDecimal oldPrice;
    private BigDecimal newPrice;
    private String remark;
}
