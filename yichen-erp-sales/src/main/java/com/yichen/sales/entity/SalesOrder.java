package com.yichen.sales.entity;

import com.baomidou.mybatisplus.annotation.TableField;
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

    /** 展示字段：明细里最晚的承诺日（M28 由 MES 回写）；null 表示整单尚未承诺 */
    @TableField(exist = false)
    private LocalDate latestPromiseDate;

    /** 展示字段：承诺日晚于客户要求日的行数（销售一眼看出哪些单承诺拖延） */
    @TableField(exist = false)
    private Integer promiseLateCount;
}
