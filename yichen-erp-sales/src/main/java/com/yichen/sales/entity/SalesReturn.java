package com.yichen.sales.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 销售退货单头（M44）
 *
 * <p>一张单只有一个客户、一个仓库、一张来源出库单；行必须引用原出库行。审核时反向做出库的五件事：
 * 回库存（SALE_RET，按原出库成本）/ 回写出库行已退量 / 冲减原出库单应收 / 四行凭证（收入+成本回冲）/
 * 置 APPROVED。</p>
 *
 * <p>口径见 docs/sales-return-design.md §5。</p>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("sales_return")
public class SalesReturn extends BaseEntity {

    private Long customerId;
    private Long warehouseId;
    /** 来源销售出库单（一张退货单只挂一张出库单） */
    private Long deliveryId;
    /** 冗余来源出库单号，列表不 join */
    private String deliveryDocNo;
    private LocalDate returnDate;
    /** 退货原因：QUALITY / WRONG_ITEM / OVER_DELIVERY / PRICE / OTHER */
    private String returnReason;
    /** 售价口径合计（冲应收、冲收入） */
    private BigDecimal totalQty;
    private BigDecimal totalAmount;
    /** 成本口径合计（回冲 6401），与售价分开记 */
    private BigDecimal totalCost;
    private Long auditorId;
    private LocalDateTime auditTime;
    private String rejectReason;

    /** 列表/详情回填（不落库） */
    @TableField(exist = false)
    private String customerName;
    @TableField(exist = false)
    private String warehouseName;
}
