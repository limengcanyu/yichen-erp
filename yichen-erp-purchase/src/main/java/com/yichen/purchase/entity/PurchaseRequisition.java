package com.yichen.purchase.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 采购申请（请购单）头，对标 SAP EBAN。
 * 状态：DRAFT / SUBMITTED / APPROVED / REJECTED / CONVERTED / CLOSED
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("pur_requisition")
public class PurchaseRequisition extends BaseEntity {

    /** MANUAL 人工 / MES 系统推送（MES 单直接落 SUBMITTED） */
    private String sourceType;

    /** 外部单号：MES 的需求批次号，跨系统反查用 */
    private String externalNo;

    private LocalDate requestDate;

    private Long requestedBy;

    private BigDecimal totalAmount;

    private Long auditorId;

    private LocalDateTime auditTime;

    /** 转采购订单后的回链 */
    private Long convertedOrderId;

    private String convertedOrderNo;

    /** 按供应商拆单生成的全部采购订单号（逗号分隔），convertedOrderId/No 记首张 */
    private String convertedOrderNos;

    private LocalDateTime convertTime;

    /**
     * 明细里最早的需求到货日（展示用，不落库）：MES 采购在途按交期分档时，
     * 「这张单有没有交期」直接决定它在 MRP 里算不算可用供给。
     */
    @TableField(exist = false)
    private LocalDate earliestDeliveryDate;
}
