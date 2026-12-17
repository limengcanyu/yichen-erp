package com.yichen.purchase.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * 采购入库单行
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("purchase_receive_item")
public class PurchaseReceiveItem extends BaseEntity {
    private Long receiveId;
    private Long orderItemId;
    private Long materialId;
    private BigDecimal quantity;
    private BigDecimal price;
    private BigDecimal amount;
    private String rowStatus;
    /** 已被已开票发票占用的数量（M12-K-B），开票累加、作废回退 */
    private BigDecimal invoicedQty;
    /** 入库批次（M16），空表示未指定批次（落 DEFAULT） */
    private String batchNo;
}
