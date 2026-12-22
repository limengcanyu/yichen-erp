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
 * 采购报价单头（M49，对标 SAP 报价 ME47）。
 *
 * <p>报价不是承诺——它不进在途（在途 = 已审核 PO 未收 + 未转单 PR 两段）、不碰库存、
 * 不出应付与凭证、不进 MRP 供给池。全生命周期只有两件事：单据状态流转 + 明细价格。
 * 选定供应商后 {@code convert} 生成**草稿**采购订单（走订单自己的提交/审批链，不绕过）。</p>
 *
 * <p>一个供应商一张报价单：中小企业实际做法是「问三家、录三张」，跨供应商的横向对比
 * 由只读接口 {@code compare} 承担，不引入询价单（RFQ）两层结构（设计 §9 Q1）。</p>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("pur_quotation")
public class PurchaseQuotation extends BaseEntity {
    private Long supplierId;
    private LocalDate quotationDate;
    /** 有效期至，NULL = 长期有效；过期后不允许提交与转单 */
    private LocalDate validUntil;
    /** 账期天数，NULL = 转单时用供应商 credit_days */
    private Integer paymentDays;
    private BigDecimal totalAmount;
    private Long auditorId;
    private LocalDateTime auditTime;
    /** 转成的采购订单（精确跳转） */
    private Long convertedOrderId;
    /** 订单号快照（订单被删后仍可审计） */
    private String convertedOrderNo;
    private LocalDateTime convertedTime;
    /** 可选来源请购单，仅追溯用，不参与任何校验 */
    private Long sourceRequisitionId;
    private String sourceRequisitionNo;

    /** 展开展示：供应商名称（列表/详情一次批量回填，不做 N+1） */
    @TableField(exist = false)
    private String supplierName;
    /** 展开展示：已过期（不落库，查询期动态判定） */
    @TableField(exist = false)
    private Boolean expired;
    /** 已过期天数（未过期或已结案为 0） */
    @TableField(exist = false)
    private Integer expiredDays;
}
