package com.yichen.inventory.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 差异结转明细视图（M87）：一行对应一条完工入库流水 */
@Data
public class CostVarianceCloseLineView {
    private Integer lineNo;
    private Long transId;
    private String workOrderNo;
    private Long materialId;
    private String materialName;
    private BigDecimal quantity;
    /** 该批当前成本（分摊基数） */
    private BigDecimal baseValue;
    /** 本次分摊额：借正贷负，与 5002 余额同向 */
    private BigDecimal shareAmount;
    private BigDecimal oldTargetAmount;
    private BigDecimal newTargetAmount;
    /** 该批已出库数量 */
    private BigDecimal realizedQty;
    /** 本行落在在库的部分 */
    private BigDecimal stockAmount;
    /** 本行进 6401 的部分 */
    private BigDecimal realizedAmount;
    private String adjustDocNo;
    private String status;
}
