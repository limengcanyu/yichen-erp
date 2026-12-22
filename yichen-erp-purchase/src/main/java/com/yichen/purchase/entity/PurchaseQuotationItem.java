package com.yichen.purchase.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 采购报价单明细（M49）。
 *
 * <p>折扣在写入时即折算成单价：{@code unitPrice = price × (1 - discountRate/100)}（4 位 HALF_UP），
 * {@code amount = unitPrice × quantity}（4 位 HALF_UP）。转单时 {@code unitPrice} 原样写进
 * 采购订单行 {@code price}，因此报价金额与转单后订单金额恒等。</p>
 *
 * <p>行交期允许为空：为空时转单**不伪造日期**，交给 PO 的 {@code resolveDeliveryDate}
 * 按「订单日期 + 物料采购提前期」推算（未维护提前期则仍为空）。这是 PO 的既有语义。</p>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("pur_quotation_item")
public class PurchaseQuotationItem extends BaseEntity {
    private Long quotationId;
    private Long materialId;
    private BigDecimal quantity;
    /** 供应商原价（本项目 PO 为不含税模型，故无税率字段） */
    private BigDecimal price;
    /** 行折扣率 0~100，100 = 免费样品 */
    private BigDecimal discountRate;
    /** 折后单价（物化，转单唯一的价源） */
    private BigDecimal unitPrice;
    private BigDecimal amount;
    /** 供应商承诺交期；空 = 转单时按物料 lead_time_days 推算 */
    private LocalDate deliveryDate;
}
