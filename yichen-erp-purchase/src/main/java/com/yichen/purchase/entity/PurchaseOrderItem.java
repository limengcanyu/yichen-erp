package com.yichen.purchase.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * 采购订单明细
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("purchase_order_item")
public class PurchaseOrderItem extends BaseEntity {
    private Long orderId;
    private Long materialId;
    private BigDecimal quantity;
    private BigDecimal price;
    private BigDecimal amount;
    private BigDecimal receivedQty;

    /** 行级预计到货日（对标 SAP EINDT） */
    private java.time.LocalDate deliveryDate;

    /** 展示字段：已开票数量（= 该行所有入库行 invoiced_qty 之和，M12-K-B） */
    @com.baomidou.mybatisplus.annotation.TableField(exist = false)
    private BigDecimal invoicedQty;
    private String rowStatus;

    /** 价格来源（M136）：AGREEMENT 协议价 / MATERIAL 物料参考进价 / MANUAL 手工录入 / NONE 无价；历史行为 NULL */
    private String priceSource;

    /** 命中的供应商价格协议行 id（仅 AGREEMENT） */
    private Long agreementId;

    /** 协议价快照（M136）：即使本行手工议价，也留下当时命中的协议价，供事后追溯 */
    private BigDecimal agreementPrice;
}
