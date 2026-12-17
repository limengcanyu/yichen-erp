package com.yichen.inventory.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * 库存台账（物料+仓库+批次 唯一）
 * 库存状态按「列」记（对标 SAP MARD）：quantity 非限制 / qcQty 质检 / blockedQty 冻结，
 * 成本单价在行上只有一份，不随状态分叉。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("inv_stock")
public class InvStock extends BaseEntity {
    private Long materialId;
    private Long warehouseId;
    private String batchNo;
    /** 非限制使用库存（可用量，SAP LABST） */
    private BigDecimal quantity;
    /** 质检库存（SAP INSME），不参与可用量 */
    private BigDecimal qcQty;
    /** 冻结库存（SAP SPEME），不参与可用量 */
    private BigDecimal blockedQty;
    private BigDecimal lockedQty;
    private BigDecimal costPrice;
    /** 安全库存（预警线），0 表示不预警 */
    private BigDecimal safetyQty;
}
