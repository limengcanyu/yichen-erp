package com.yichen.inventory.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * 生产成本差异结转明细（M87）：一行对应一条完工入库流水。
 *
 * <p>{@code oldTargetAmount} 是反做的支点：反做按「设回原目标金额」执行，
 * 而不是「减掉本次分摊」——重估本身是「设成目标值」语义，所以精确可逆（M59-B D9）。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("inv_cost_variance_close_line")
public class InvCostVarianceCloseLine extends BaseEntity {
    private Long closeId;
    private Integer lineNo;
    /** inv_transaction.id（完工入库流水） */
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
    /** 该批已出库数量（分摊时点） */
    private BigDecimal realizedQty;
    /** 本行落在在库的部分（解释字段，权威值见 inv_cost_adjust） */
    private BigDecimal stockAmount;
    /** 本行进 6401 的部分（解释字段） */
    private BigDecimal realizedAmount;
    private String adjustDocNo;
}
