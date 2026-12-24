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
    /** 序列号清单（M65）：逗号/换行分隔，仅 tracking=SERIAL 的物料使用；数量必须等于个数 */
    private String serialNos;
    private BigDecimal quantity;
    private BigDecimal costAmount;
    private BigDecimal unitCost;

    @TableField(exist = false)
    private String materialCode;
    @TableField(exist = false)
    private String materialName;
}
