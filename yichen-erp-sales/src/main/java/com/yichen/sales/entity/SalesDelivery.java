package com.yichen.sales.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 销售出库单头
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("sales_delivery")
public class SalesDelivery extends BaseEntity {
    private Long orderId;

    /** 展示字段：来源销售订单号（列表/详情回填，不落库） */
    @com.baomidou.mybatisplus.annotation.TableField(exist = false)
    private String orderNo;
    private Long customerId;
    private Long warehouseId;
    private LocalDate deliveryDate;
    private BigDecimal totalQty;
    private Long auditorId;
    private LocalDateTime auditTime;
}
