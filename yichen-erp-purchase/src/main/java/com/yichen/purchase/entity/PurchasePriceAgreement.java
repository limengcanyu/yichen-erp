package com.yichen.purchase.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 供应商价格协议（M136，设计见 {@code docs/supplier-price-agreement-design.md}）。
 *
 * <p><b>单一价、无数量阶梯</b>（设计 D1）：采购谈的是年度/季度框架价，量价差异走既有询价/比价（M49 采购报价单）。
 * 这与 SAP 采购信息记录（ME11 维护 EINA/EINE，条件价 + 有效期）的默认形态一致；
 * 销售侧的「数量阶梯」是因为同一个客户买 1 件和买 100 件谈的是两个价，采购侧没有这个常态。</p>
 *
 * <p>状态复用 {@link BaseEntity#getStatus()}：{@code ENABLED} / {@code DISABLED}。
 * 停用行**仍占唯一索引键**（设计 D5）：同一供应商同物料同生效起点不允许留两条互相矛盾的价。</p>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("pur_price_agreement")
public class PurchasePriceAgreement extends BaseEntity {

    public static final String ENABLED = "ENABLED";
    public static final String DISABLED = "DISABLED";

    private Long supplierId;
    private Long materialId;

    /** 不含税单价（全线不含税，税额在发票侧算；设计 D7 风险对策） */
    private BigDecimal price;

    /** 生效起点，NULL = 无起点（-∞） */
    private LocalDate validFrom;

    /** 生效终点（含），NULL = 无终点（+∞） */
    private LocalDate validTo;

    /**
     * 展示字段：供应商名称 / 物料编码与名称。
     * <p>坑 58：列表、详情、取价结果都必须回填，统一走 {@code PurchasePriceAgreementService.fillNames}。
     */
    @TableField(exist = false)
    private String supplierName;

    @TableField(exist = false)
    private String materialCode;

    @TableField(exist = false)
    private String materialName;
}
