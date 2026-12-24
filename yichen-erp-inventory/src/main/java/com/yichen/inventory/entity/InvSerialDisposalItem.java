package com.yichen.inventory.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * 处置单明细：一件一行。{@code serialId} 是审核时改档案的抓手，
 * {@code serialNo} 冗余存一份——档案被删掉也要看得出「这单处置了哪个号」。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("inv_serial_disposal_item")
public class InvSerialDisposalItem extends BaseEntity {

    private Long disposalId;

    private Long materialId;

    /** base_serial.id */
    private Long serialId;

    private String serialNo;

    /** 审核时回填：报废出库流水的 cost_amount（正数）；让步接收为 null */
    private BigDecimal costAmount;
}
