package com.yichen.purchase.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * 采购订单明细
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("purchase_order_item")
public class PurchaseOrderItem extends BaseEntity {
    private Long orderId;
    private Long materialId;
    private BigDecimal quantity;
    private BigDecimal price;
    private BigDecimal amount;
    private BigDecimal receivedQty;

    /**
     * 税率快照（M144）：{@code amount} 仍是<b>价税合计</b>，本行税率来自物料默认值或请求覆盖。
     * <p>入库行继承它而不重新读物料——物料改税率不该让已下单的行税额漂移。</p>
     */
    private BigDecimal taxRate;

    /** 不含税金额（M144）：{@code net = round(amount / (1 + rate))}，历史行为 NULL（按税 0 兜底） */
    private BigDecimal netAmount;

    /** 税额（M144）：{@code tax = amount − net}，保证两者相加等于 {@code amount} */
    private BigDecimal taxAmount;

    /**
     * 价税模式快照（M146）：{@code INCLUSIVE} 价内（单价含税）/ {@code EXCLUSIVE} 价外（单价不含税）。
     * <p>从上游行继承而非按当前单据头重取——上游改了口径也不该让已下的行金额漂移。</p>
     */
    private String taxMode;

    /** 行级预计到货日（对标 SAP EINDT） */
    private java.time.LocalDate deliveryDate;

    /** 展示字段：已开票数量（= 该行所有入库行 invoiced_qty 之和，M12-K-B） */
    @com.baomidou.mybatisplus.annotation.TableField(exist = false)
    private BigDecimal invoicedQty;
    private String rowStatus;

    /** 价格来源（M136）：AGREEMENT 协议价 / MATERIAL 物料参考进价 / MANUAL 手工录入 / NONE 无价；历史行为 NULL */
    private String priceSource;

    /** 命中的供应商价格协议行 id（仅 AGREEMENT） */
    private Long agreementId;

    /** 协议价快照（M136）：即使本行手工议价，也留下当时命中的协议价，供事后追溯 */
    private BigDecimal agreementPrice;
}
