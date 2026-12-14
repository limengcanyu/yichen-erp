package com.yichen.inventory.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 库存调拨单：审核时从调出仓扣（按源仓成本结转）、调入仓加
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("inv_transfer")
public class InvTransfer extends BaseEntity {
    private LocalDate transferDate;
    private Long fromWarehouseId;
    private Long toWarehouseId;
    private Long auditorId;
    private LocalDateTime auditTime;
    private BigDecimal totalQty;
}
