package com.yichen.sales.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 销售订单明细
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("sales_order_item")
public class SalesOrderItem extends BaseEntity {
    private Long orderId;
    private Long materialId;
    private BigDecimal quantity;
    private BigDecimal price;
    private BigDecimal amount;
    private BigDecimal deliveredQty;
    /** 行级交货期（客户要求到货日） */
    private LocalDate deliveryDate;
    /**
     * 承诺交货日（我方答应哪天交，M28 由 MES 交期承诺算完回写）。
     * 与 {@link #deliveryDate} 并存，可晚可早；**不参与 MRP 需求日**，只作为对客户的答复依据。
     */
    private LocalDate promisedDate;
    private String rowStatus;
}
