package com.yichen.sales.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * 销售出库单行
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("sales_delivery_item")
public class SalesDeliveryItem extends BaseEntity {
    private Long deliveryId;
    private Long orderItemId;
    private Long materialId;
    /** 出库批次（M16-B）：空 = FIFO 自动分配 */
    private String batchNo;
    /** 序列号清单（M65）：逗号/换行分隔，仅 tracking=SERIAL 的物料使用；数量必须等于个数 */
    private String serialNos;
    private BigDecimal quantity;
    private BigDecimal price;
    private BigDecimal amount;

    /** 税率（M145）：继承销售订单行快照，凭证按它把收入拆成「净额 + 销项税」 */
    private BigDecimal taxRate;

    /** 不含税收入（M145）：历史行为 NULL（读取侧按「税 0、净额=合计」兜底） */
    private BigDecimal netAmount;

    /** 销项税额（M145）：{@code tax = amount − net} */
    private BigDecimal taxAmount;

    /**
     * 价税模式快照（M146）：{@code INCLUSIVE} 价内（单价含税）/ {@code EXCLUSIVE} 价外（单价不含税）。
     * <p>从上游行继承而非按当前单据头重取——上游改了口径也不该让已下的行金额漂移。</p>
     */
    private String taxMode;
    /** 已退货数量（M44）：可退量 = quantity − returned_qty；订单行可补发量也认它 */
    private BigDecimal returnedQty;
    /** 该行实际出库成本（M44 起审核时回写）：销售退货「按原成本回冲」的唯一可靠来源 */
    private BigDecimal costAmount;
    private String rowStatus;
}
