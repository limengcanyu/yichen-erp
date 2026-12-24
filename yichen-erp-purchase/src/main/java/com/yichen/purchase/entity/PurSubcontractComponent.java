package com.yichen.purchase.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * 委外组件行（M60）：应发量 = 单位用量 × 成品订单数量。
 *
 * <p>issuedQty 是「曾发出多少」的事实，退料另立 returnedQty，
 * 在外的量在读取侧算（AGENTS.md 坑 51）。</p>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("pur_subcontract_component")
public class PurSubcontractComponent extends BaseEntity {

    private Long itemId;
    private Long subcontractId;
    private Integer lineNo;
    private Long materialId;
    private BigDecimal qtyPerUnit;
    private BigDecimal requiredQty;
    private BigDecimal issuedQty;
    private BigDecimal returnedQty;

    @TableField(exist = false)
    private String materialCode;
    @TableField(exist = false)
    private String materialName;
    /** 可发量 = 应发 − 已发（不给负数） */
    @TableField(exist = false)
    private BigDecimal pendingQty;
    /** 可退量 = 已发 − 已退 − 已耗用 */
    @TableField(exist = false)
    private BigDecimal returnableQty;
}
