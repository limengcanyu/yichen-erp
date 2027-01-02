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

    /** 头级冗余：明细最早交期（列表筛选逾期用） */
    private LocalDate deliveryDate;

    /** 展示字段：逾期天数（仅已审批未收完且交期已过为正） */
    @com.baomidou.mybatisplus.annotation.TableField(exist = false)
    private Integer overdueDays;

    /** 展示字段：未收数量合计 */
    @com.baomidou.mybatisplus.annotation.TableField(exist = false)
    private BigDecimal openQty;
    /** 展示字段：已入库金额（本单所有入库单对应应付金额合计） */
    @com.baomidou.mybatisplus.annotation.TableField(exist = false)
    private BigDecimal receivedAmount;

    /** 展示字段：已开票金额（上述应付的已开票合计） */
    @com.baomidou.mybatisplus.annotation.TableField(exist = false)
    private BigDecimal invoicedAmount;

    /** 展示字段：开票状态 NOT_INVOICED / PARTIAL / INVOICED（分母是已入库金额） */
    @com.baomidou.mybatisplus.annotation.TableField(exist = false)
    private String invoiceStatus;

    /** 来源请购单 id（转单生成时写入，手工/开放平台创建为空） */
    private Long sourcePrId;

    /** 来源请购单号（列表展示与筛选，免 join） */
    private String sourcePrNo;

    /** 来源采购报价单 id（M49，报价转单生成时写入） */
    private Long sourceQuotationId;

    /** 来源报价单号快照（M49） */
    private String sourceQuotationNo;

    /** 账期天数，覆盖供应商默认；NULL = 用供应商账期（M38） */
    private Integer paymentDays;
    private BigDecimal totalAmount;

    /**
     * 价税模式（M146）：{@code INCLUSIVE} 价内（单价含税，默认）/ {@code EXCLUSIVE} 价外（单价不含税）。
     * <p>整张单一个口径；行上同样快照该值，出库/入库行继承订单行、退货行继承来源行，
     * 所以「同一张单一半价内一半价外」不可能出现。</p>
     */
    private String taxMode;
    /** DRAFT / SUBMITTED / APPROVED / REJECTED / CLOSED */
    private Long auditorId;
    private LocalDateTime auditTime;
}
