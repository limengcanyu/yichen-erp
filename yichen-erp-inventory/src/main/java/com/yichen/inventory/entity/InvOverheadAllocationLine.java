package com.yichen.inventory.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * 制造费用分配明细（M59-B）：<b>入库流水粒度</b>（设计 D8）。
 *
 * <p>一个工单分批入库就有几行——按工单分摊再压到最后一张入库单上，会让那批单价虚高、前几批虚低。
 * {@code oldTargetAmount} 是反分配的回退目标（重估是「设成目标值」而不是「加差额」，所以可逆）。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("inv_overhead_allocation_line")
public class InvOverheadAllocationLine extends BaseEntity {
    private Long allocationId;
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
}
