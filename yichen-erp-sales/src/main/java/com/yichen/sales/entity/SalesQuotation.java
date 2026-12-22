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
 * 销售报价单头（M48）。
 *
 * <p>报价不是合同：不占信用额度、不进 MRP 待交行、不碰库存、不出应收与凭证。
 * 它只表达「给客户的价目意向 + 有效期」，客户确认后转成销售订单（{@code CONVERTED}）。</p>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("sales_quotation")
public class SalesQuotation extends BaseEntity {
    private Long customerId;
    private LocalDate quotationDate;
    /** 报价有效期至；NULL = 长期有效（SAP VBAK-ANGDT 为空同义） */
    private LocalDate validUntil;
    /** 报价含账期条件，转单继承；NULL = 用客户账期（M38） */
    private Integer paymentDays;
    private BigDecimal totalAmount;
    private Long auditorId;
    private LocalDateTime auditTime;

    /** 转成的销售订单（精确跳转） */
    private Long convertedOrderId;
    /** 订单号快照：订单被删后仍可审计 */
    private String convertedOrderNo;
    private LocalDateTime convertedTime;

    /** 展示字段：是否已过期（validUntil 非空且早于今天，且状态未结） */
    @TableField(exist = false)
    private Boolean expired;

    /** 展示字段：已过期天数 */
    @TableField(exist = false)
    private Integer expiredDays;
}
