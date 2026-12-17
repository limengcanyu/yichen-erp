package com.yichen.inventory.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * 盘点单明细：book_qty 创建时快照，diff_qty = 实盘 - 账面
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("inv_check_item")
public class InvCheckItem extends BaseEntity {
    private Long checkId;
    private Long materialId;
    /** 盘点批次（M16-B）：空 = DEFAULT 桶 */
    private String batchNo;
    private BigDecimal bookQty;
    private BigDecimal realQty;
    private BigDecimal diffQty;
    private BigDecimal price;
    private BigDecimal amount;
    private String rowStatus;
}
