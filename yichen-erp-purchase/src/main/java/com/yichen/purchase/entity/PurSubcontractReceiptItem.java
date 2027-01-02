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

    /**
     * 加工费税率（M144）：取<b>成品物料</b>的默认税率（委外是供应商就加工劳务开票，按成品税率走）。
     * <p>组件成本是我方发出去的物料成本，不涉税，不进拆分。</p>
     */
    private BigDecimal taxRate;

    /** 本行不含税金额（M144）= 组件成本 + 加工费净额 */
    private BigDecimal netAmount;

    /** 加工费进项税额（M144）：只有加工费部分有税 */
    private BigDecimal taxAmount;

    /**
     * 价税模式快照（M146）：{@code INCLUSIVE} 价内（单价含税）/ {@code EXCLUSIVE} 价外（单价不含税）。
     * <p>从上游行继承而非按当前单据头重取——上游改了口径也不该让已下的行金额漂移。</p>
     */
    private String taxMode;

    @TableField(exist = false)
    private String materialCode;
    @TableField(exist = false)
    private String materialName;
}
