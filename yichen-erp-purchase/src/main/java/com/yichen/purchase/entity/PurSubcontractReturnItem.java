package com.yichen.purchase.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/** 委外退料明细（M60）：按该组件原发料的加权单位成本计价 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("pur_subcontract_return_item")
public class PurSubcontractReturnItem extends BaseEntity {

    private Long returnId;
    private Long subcontractId;
    private Integer lineNo;
    private Long componentId;
    private Long materialId;
    private String batchNo;
    private BigDecimal quantity;
    private BigDecimal costAmount;
    private BigDecimal unitCost;

    @TableField(exist = false)
    private String materialCode;
    @TableField(exist = false)
    private String materialName;
}
