package com.yichen.purchase.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/** 委外收货明细（M60）：unit_cost =（组件成本 + 加工费）÷ 数量，建库存批次用它 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("pur_subcontract_receipt_item")
public class PurSubcontractReceiptItem extends BaseEntity {

    private Long receiptId;
    private Long subcontractId;
    private Integer lineNo;
    private Long itemId;
    private Long materialId;
    private String batchNo;
    private BigDecimal quantity;
    private BigDecimal componentCostAmount;
    private BigDecimal processingAmount;
    private BigDecimal unitCost;

    @TableField(exist = false)
    private String materialCode;
    @TableField(exist = false)
    private String materialName;
}
