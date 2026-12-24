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
    /** 序列号清单（M65）：逗号/换行分隔，仅 tracking=SERIAL 的物料使用；数量必须等于个数 */
    private String serialNos;
    private BigDecimal quantity;
    private BigDecimal componentCostAmount;
    private BigDecimal processingAmount;
    private BigDecimal unitCost;

    @TableField(exist = false)
    private String materialCode;
    @TableField(exist = false)
    private String materialName;
}
