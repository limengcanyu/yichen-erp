package com.yichen.sales.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 销售订单明细
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("sales_order_item")
public class SalesOrderItem extends BaseEntity {
    private Long orderId;
    private Long materialId;
    private BigDecimal quantity;
    private BigDecimal price;
    private BigDecimal amount;

    /**
     * 税率快照（M145）：{@code amount} 仍是<b>价税合计</b>，本行税率来自物料默认值或请求覆盖。
     * <p>出库行继承它而不重新读物料——物料改税率不该让已下单的行税额漂移。</p>
     */
    private BigDecimal taxRate;

    /** 不含税金额（M145）：{@code net = round(amount / (1 + rate))}，历史行为 NULL（按税 0 兜底） */
    private BigDecimal netAmount;

    /** 税额（M145）：{@code tax = amount − net}，保证两者相加等于 {@code amount} */
    private BigDecimal taxAmount;

    /**
     * 价税模式快照（M146）：{@code INCLUSIVE} 价内（单价含税）/ {@code EXCLUSIVE} 价外（单价不含税）。
     * <p>从上游行继承而非按当前单据头重取——上游改了口径也不该让已下的行金额漂移。</p>
     */
    private String taxMode;
    private BigDecimal deliveredQty;
    /** 行级交货期（客户要求到货日） */
    private LocalDate deliveryDate;
    /**
     * 承诺交货日（我方答应哪天交，M28 由 MES 交期承诺算完回写）。
     * 与 {@link #deliveryDate} 并存，可晚可早；**不参与 MRP 需求日**，只作为对客户的答复依据。
     */
    private LocalDate promisedDate;
    private String rowStatus;

    /**
     * 价格来源（M135）：{@code AGREEMENT} 协议价 / {@code MATERIAL} 物料参考价 /
     * {@code MANUAL} 手工录入 / {@code NONE} 无价。历史行为 {@code NULL}。
     */
    private String priceSource;

    /** 命中的客户价格协议行 id（仅 {@code AGREEMENT}） */
    private Long agreementId;

    /**
     * 协议价快照（M135）：即使本行手工改价，也留下当时命中的协议价，
     * 事后能回答「这单为什么没按协议价」（设计 D6）。
     */
    private BigDecimal agreementPrice;
}
