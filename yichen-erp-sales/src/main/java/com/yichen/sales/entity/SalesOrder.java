package com.yichen.sales.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 销售订单头
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("sales_order")
public class SalesOrder extends BaseEntity {
    private Long customerId;
    private LocalDate orderDate;
    /** 头级冗余：明细最早交期，真值在行 */
    private LocalDate deliveryDate;
    private BigDecimal totalAmount;
    private Long auditorId;
    private LocalDateTime auditTime;
}
