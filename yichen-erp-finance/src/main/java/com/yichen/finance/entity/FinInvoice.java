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

    /** 方向：正常票 */
    public static final String DIRECTION_NORMAL = "NORMAL";
    /** 方向：红字票（金额仍为正数，净额 = NORMAL − RED） */
    public static final String DIRECTION_RED = "RED";

    private String invoiceType;
    private Long targetId;
    private String sourceNo;
    private Long partnerId;
    private String invoiceNo;
    private String invoiceTitle;
    private String taxNo;
    private LocalDate invoiceDate;
    private BigDecimal amount;
    /**
     * 本票的采购价差（M104）：结清时「发票累计额 − 暂估应付额」的差额，正 = 发票高于入库、负 = 低于入库。
     * 红字票取其相反数，作废/红冲按本字段反向（不按当前余额重算，见 {@code docs/invoice-price-diff-design.md} §5.2）。
     */
    private BigDecimal priceDiffAmount;
    private LocalDateTime issuedTime;
    private LocalDateTime voidTime;

    /** NORMAL 正常票 / RED 红字票（M46） */
    private String direction;
    /** 红字引用的原发票 id */
    private Long originalInvoiceId;
    /** 红字关联的退货单类型：PUR_RET / SAL_RET */
    private String sourceBizType;
    /** 红字关联的退货单 id */
    private Long sourceBizId;

    /** 展示字段：原发票号（红字行展示用） */
    @com.baomidou.mybatisplus.annotation.TableField(exist = false)
    private String originalDocNo;

    /** 展示字段：来源采购订单号（仅进项，经 应付→入库单→采购订单 两跳回填） */
    @com.baomidou.mybatisplus.annotation.TableField(exist = false)
    private String purchaseOrderNo;

    /** 明细行（M12-K-B），详情接口按 line_no 返回 */
    @com.baomidou.mybatisplus.annotation.TableField(exist = false)
    private java.util.List<FinInvoiceItem> items;

    /** 是否红字票（序列化为 JSON 的 red 字段，前端判断用；不是数据库列） */
    public boolean isRed() {
        return DIRECTION_RED.equals(direction);
    }
}
