package com.yichen.purchase.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * 采购退货单行（M43）：来源入库行必填，价格与批次从这里继承
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("purchase_return_item")
public class PurchaseReturnItem extends BaseEntity {

    private Long returnId;
    /** 来源入库行（必填） */
    private Long receiveItemId;
    /** 来源入库单（冗余：应付冲减与凭证按入库单粒度） */
    private Long receiveId;
    /** 来源订单行，可空（无订单的入库） */
    private Long orderItemId;
    private Long materialId;
    /** 从入库行继承，退货必须同批 */
    private String batchNo;
    /** 序列号清单（M65）：逗号/换行分隔，仅 tracking=SERIAL 的物料使用；数量必须等于个数 */
    private String serialNos;
    private BigDecimal quantity;
    /** 原入库单价，服务端强制取 */
    private BigDecimal price;
    private BigDecimal amount;
    private String rowStatus;

    /** 明细展示回填（不落库） */
    @TableField(exist = false)
    private String materialCode;
    @TableField(exist = false)
    private String materialName;
    @TableField(exist = false)
    private String receiveDocNo;
    /** 来源入库行当时的入库数量与已退量（退货前快照，便于对账） */
    @TableField(exist = false)
    private BigDecimal receivedQty;
    @TableField(exist = false)
    private BigDecimal returnedQty;
}
