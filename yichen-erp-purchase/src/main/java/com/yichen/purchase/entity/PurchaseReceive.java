package com.yichen.purchase.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 采购入库单头
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("purchase_receive")
public class PurchaseReceive extends BaseEntity {
    private Long orderId;

    /** 展示字段：来源采购订单号（列表/详情回填，不落库） */
    @com.baomidou.mybatisplus.annotation.TableField(exist = false)
    private String orderNo;
    private Long supplierId;
    private Long warehouseId;
    private LocalDate receiveDate;
    private BigDecimal totalQty;
    private Long auditorId;
    private LocalDateTime auditTime;
}
