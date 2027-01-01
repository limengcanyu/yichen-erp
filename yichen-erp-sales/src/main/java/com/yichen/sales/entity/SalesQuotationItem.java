package com.yichen.sales.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 销售报价单明细（M48）。
 *
 * <p>折扣在写入时即折算成单价：{@code unitPrice = price × (1 - discountRate/100)}（4 位 HALF_UP），
 * {@code amount = unitPrice × quantity}（4 位 HALF_UP）。转单时 {@code unitPrice} 原样写进
 * 订单行 {@code price}，因此报价金额与转单后订单金额恒等。</p>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("sales_quotation_item")
public class SalesQuotationItem extends BaseEntity {
    private Long quotationId;
    private Long materialId;
    private BigDecimal quantity;
    /** 标准单价（报价原价） */
    private BigDecimal price;
    /** 行折扣率 0~100，100 = 赠送 */
    private BigDecimal discountRate;
    /** 折后单价（物化，转单唯一的价源） */
    private BigDecimal unitPrice;
    private BigDecimal amount;
    /** 预计交期，转单继承为订单行交期 */
    private LocalDate deliveryDate;

    /**
     * 价格来源（M135）：口径同 {@link SalesOrderItem#getPriceSource()}。
     * <b>此处 {@link #price} 是折扣前基价</b>，协议价填的也是基价（设计 D8）。
     */
    private String priceSource;

    /** 命中的客户价格协议行 id（仅 AGREEMENT） */
    private Long agreementId;

    /** 协议价快照（M135）：供事后追溯，不参与金额计算 */
    private BigDecimal agreementPrice;
}
