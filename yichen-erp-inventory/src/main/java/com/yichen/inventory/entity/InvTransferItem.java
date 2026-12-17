package com.yichen.inventory.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * 调拨单明细：审核时回写结转成本 price
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("inv_transfer_item")
public class InvTransferItem extends BaseEntity {
    private Long transferId;
    private Long materialId;
    /** 调拨批次（M16-B）：空 = 源仓 FIFO 分配 */
    private String batchNo;
    private BigDecimal quantity;
    private BigDecimal price;
    private String rowStatus;
}
