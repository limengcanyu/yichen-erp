package com.yichen.sales.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * 销售出库单行
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("sales_delivery_item")
public class SalesDeliveryItem extends BaseEntity {
    private Long deliveryId;
    private Long orderItemId;
    private Long materialId;
    private BigDecimal quantity;
    private BigDecimal price;
    private BigDecimal amount;
    private String rowStatus;
}
