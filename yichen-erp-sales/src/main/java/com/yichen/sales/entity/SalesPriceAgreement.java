package com.yichen.sales.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 客户价格协议（M135，设计见 {@code docs/customer-price-agreement-design.md}）。
 *
 * <p><b>阶梯只存下界</b>：{@link #minQty} 是本档起点，上界由「同客户同物料的下一档」隐式封顶。
 * 不存 {@code maxQty}——否则最后一档只能是 NULL(=+∞)，相邻两档天然重叠，
 * 按「区间重叠」判据会把一组正确的阶梯价判成冲突（AGENTS 坑 24 的反面用法）。</p>
 *
 * <p>状态复用 {@link BaseEntity#getStatus()}：{@code ENABLED} / {@code DISABLED}。
 * 停用行**仍占唯一索引键**（设计 D5）：同一客户同物料同档位不允许留两条互相矛盾的价。</p>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("sal_price_agreement")
public class SalesPriceAgreement extends BaseEntity {

    public static final String ENABLED = "ENABLED";
    public static final String DISABLED = "DISABLED";

    private Long customerId;
    private Long materialId;

    /** 本档数量下界（含） */
    private BigDecimal minQty;

    private BigDecimal price;

    /** 生效起点，NULL = 无起点（-∞） */
    private LocalDate validFrom;

    /** 生效终点（含），NULL = 无终点（+∞） */
    private LocalDate validTo;

    /**
     * 展示字段：客户名称 / 物料编码与名称。
     * <p>坑 58：列表、详情、取价结果都必须回填，统一走 {@code SalesPriceAgreementService.of()}。
     */
    @TableField(exist = false)
    private String customerName;

    @TableField(exist = false)
    private String materialCode;

    @TableField(exist = false)
    private String materialName;
}
