package com.yichen.finance.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/** 发票登记：销项关联应收，进项关联应付 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("fin_invoice")
public class FinInvoice extends BaseEntity {
    private String invoiceType;
    private Long targetId;
    private String sourceNo;
    private Long partnerId;
    private String invoiceNo;
    private String invoiceTitle;
    private String taxNo;
    private LocalDate invoiceDate;
    private BigDecimal amount;
    private LocalDateTime issuedTime;
    private LocalDateTime voidTime;

    /** 展示字段：来源采购订单号（仅进项，经 应付→入库单→采购订单 两跳回填） */
    @com.baomidou.mybatisplus.annotation.TableField(exist = false)
    private String purchaseOrderNo;

    /** 明细行（M12-K-B），详情接口按 line_no 返回 */
    @com.baomidou.mybatisplus.annotation.TableField(exist = false)
    private java.util.List<FinInvoiceItem> items;
}
