package com.yichen.inventory.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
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
 * 库存日结快照·仓库维度（M113）：某物料在某仓某日的结存数量与金额。
 *
 * <p>与 {@link InvStockDaily} 并存：后者是跨仓合计（周转报表的分母），本表是仓级明细。
 * 两表的不变量是「任一 (日期, 物料) 上 Σ仓 == 物料级」，靠 {@code StockDailyService} 的同循环双写保证。
 *
 * <p>不继承 {@code BaseEntity}（同 {@link InvStockDaily}）：快照是统计表，无单据号/版本/软删除语义。
 */
@Data
@TableName("inv_stock_daily_wh")
public class InvStockDailyWh implements Serializable {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    @TableField(fill = FieldFill.INSERT)
    private Long tenantId;

    /** 仓库 ID；老数据/异常流水可能为 0，报表按「未指定仓」单列 */
    private Long warehouseId;
    private Long materialId;
    private LocalDate statDate;
    /** 该仓当天非限制结存 */
    private BigDecimal quantity;
    private BigDecimal qcQty;
    private BigDecimal blockedQty;
    /** 三状态共同承担的结存金额 */
    private BigDecimal stockValue;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdTime;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedTime;
}
