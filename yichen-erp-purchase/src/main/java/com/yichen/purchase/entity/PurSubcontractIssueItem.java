package com.yichen.purchase.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/** 委外发料明细（M60）：batch_no 为空表示按 FIFO 自动跨批，cost_amount 是实际出库成本 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("pur_subcontract_issue_item")
public class PurSubcontractIssueItem extends BaseEntity {

    private Long issueId;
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
