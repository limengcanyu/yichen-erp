package com.yichen.inventory.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 库存盘点单：创建时快照账面数量，审核时按差异修正台账
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("inv_check")
public class InvCheck extends BaseEntity {
    private LocalDate checkDate;
    private Long warehouseId;
    private Long auditorId;
    private LocalDateTime auditTime;
    private BigDecimal totalBookQty;
    private BigDecimal totalRealQty;
    private BigDecimal totalDiffQty;
}
