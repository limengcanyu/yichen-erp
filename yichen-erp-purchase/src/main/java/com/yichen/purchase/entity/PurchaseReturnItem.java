package com.yichen.purchase.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * 采购退货单行（M43）：来源入库行必填，价格与批次从这里继承
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("purchase_return_item")
public class PurchaseReturnItem extends BaseEntity {

    private Long returnId;
    /** 来源入库行（必填） */
    private Long receiveItemId;
    /** 来源入库单（冗余：应付冲减与凭证按入库单粒度） */
    private Long receiveId;
    /** 来源订单行，可空（无订单的入库） */
    private Long orderItemId;
    private Long materialId;
    /** 从入库行继承，退货必须同批 */
    private String batchNo;
    /** 序列号清单（M65）：逗号/换行分隔，仅 tracking=SERIAL 的物料使用；数量必须等于个数 */
    private String serialNos;
    private BigDecimal quantity;
    /** 原入库单价，服务端强制取 */
    private BigDecimal price;
    private BigDecimal amount;

    /**
     * 税率（M144）：<b>继承来源入库行</b>的税率，绝不重取物料当前值。
     * <p>退货冲的是当时那笔进项税，用今天的税率去冲会把 2221-01 冲歪（设计 R5 锁死）。</p>
     */
    private BigDecimal taxRate;

    /** 退货净额（M144）：{@code net = round(amount / (1 + rate))}，历史行为 NULL（按税 0 兜底） */
    private BigDecimal netAmount;

    /** 冲回的进项税额（M144）：{@code tax = amount − net}，退货凭证红字冲 2221-01 */
    private BigDecimal taxAmount;

    /**
     * 价税模式快照（M146）：{@code INCLUSIVE} 价内（单价含税）/ {@code EXCLUSIVE} 价外（单价不含税）。
     * <p>从上游行继承而非按当前单据头重取——上游改了口径也不该让已下的行金额漂移。</p>
     */
    private String taxMode;
    private String rowStatus;

    /** 明细展示回填（不落库） */
    @TableField(exist = false)
    private String materialCode;
    @TableField(exist = false)
    private String materialName;
    @TableField(exist = false)
    private String receiveDocNo;
    /** 来源入库行当时的入库数量与已退量（退货前快照，便于对账） */
    @TableField(exist = false)
    private BigDecimal receivedQty;
    @TableField(exist = false)
    private BigDecimal returnedQty;
}
