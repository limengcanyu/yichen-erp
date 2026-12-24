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
    /** 已退货数量（M44）：可退量 = quantity − returned_qty；订单行可补发量也认它 */
    private BigDecimal returnedQty;
    /** 该行实际出库成本（M44 起审核时回写）：销售退货「按原成本回冲」的唯一可靠来源 */
    private BigDecimal costAmount;
    private String rowStatus;
}
