package com.yichen.inventory.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * 库存台账（物料+仓库+批次 唯一）
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("inv_stock")
public class InvStock extends BaseEntity {
    private Long materialId;
    private Long warehouseId;
    private String batchNo;
    private BigDecimal quantity;
    private BigDecimal lockedQty;
    private BigDecimal costPrice;
    /** 安全库存（预警线），0 表示不预警 */
    private BigDecimal safetyQty;
}
