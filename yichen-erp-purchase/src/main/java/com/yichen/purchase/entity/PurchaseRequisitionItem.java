package com.yichen.purchase.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/** 采购申请明细行 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("pur_requisition_item")
public class PurchaseRequisitionItem extends BaseEntity {

    private Long requisitionId;

    private Integer lineNo;

    private Long materialId;

    private BigDecimal quantity;

    /** 建议单价（MES 推的是物料采购价，可空） */
    private BigDecimal price;

    private BigDecimal amount;
}
