package com.yichen.inventory.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 库存流水（每次变动留痕，正入负出）
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("inv_transaction")
public class InvTransaction extends BaseEntity {
    private Long materialId;
    private Long warehouseId;
    private String batchNo;
    private String transType;
    private String bizType;
    private Long bizId;
    private String bizNo;
    private BigDecimal quantity;
    private BigDecimal costAmount;
    private BigDecimal balanceQty;
    private LocalDateTime transTime;
}
