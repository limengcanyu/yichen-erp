package com.yichen.purchase.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 采购订单头
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("purchase_order")
public class PurchaseOrder extends BaseEntity {
    private Long supplierId;
    private LocalDate orderDate;
    private BigDecimal totalAmount;
    /** DRAFT / SUBMITTED / APPROVED / REJECTED / CLOSED */
    private Long auditorId;
    private LocalDateTime auditTime;
}
