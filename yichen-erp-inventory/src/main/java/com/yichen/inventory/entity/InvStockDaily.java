package com.yichen.inventory.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.io.Serializable;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 库存日结快照：物料某日的跨仓终结存数量与金额。
 * 不继承 BaseEntity——快照是按日聚合的统计表，无单据号/版本/软删除语义；
 * 唯一键 (tenant_id, material_id, stat_date)，由租户上下文自动隔离。
 */
@Data
@TableName("inv_stock_daily")
public class InvStockDaily implements Serializable {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    @TableField(fill = com.baomidou.mybatisplus.annotation.FieldFill.INSERT)
    private Long tenantId;

    private Long materialId;
    private LocalDate statDate;
    /** 日终结存数量（非限制使用库存，跨仓合计） */
    private BigDecimal quantity;
    /** 日终结存质检库存（跨仓合计，不计入可用量） */
    private BigDecimal qcQty;
    /** 日终结存冻结库存（跨仓合计，不计入可用量） */
    private BigDecimal blockedQty;
    private BigDecimal stockValue;

    @TableField(fill = com.baomidou.mybatisplus.annotation.FieldFill.INSERT)
    private LocalDateTime createdTime;

    @TableField(fill = com.baomidou.mybatisplus.annotation.FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedTime;
}
