package com.yichen.inventory.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 分配明细一行（M59-B）：一条完工入库流水 */
@Data
public class OverheadAllocationLineView {
    private Integer lineNo;
    private Long transId;
    private String workOrderNo;
    private Long materialId;
    private String materialName;
    private BigDecimal quantity;
    private BigDecimal baseValue;
    private BigDecimal shareAmount;
    private BigDecimal oldTargetAmount;
    private BigDecimal newTargetAmount;
    private String adjustDocNo;
    private String status;
    /** 只读提示：这条流水的分摊额为 0（基数为 0），不影响 Σ分摊 */
    private boolean zeroBase;
}
