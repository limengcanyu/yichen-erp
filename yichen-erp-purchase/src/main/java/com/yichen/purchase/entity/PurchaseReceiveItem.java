package com.yichen.purchase.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;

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
    /**
     * 已被退货单退掉的数量（M43）。可退 = quantity − returnedQty。
     * 与 invoicedQty 同款：只能由退货审核累加、删单不回退（退货单只能删草稿，草稿不动库存）。
     */
    private BigDecimal returnedQty;
    /** 入库批次（M16），空表示未指定批次（落 DEFAULT） */
    private String batchNo;
    /** 序列号清单（M65）：逗号/换行分隔，仅 tracking=SERIAL 的物料使用；数量必须等于个数 */
    private String serialNos;
    /** 供应商批号（M16-C，对应 SAP LICHA） */
    private String supplierBatchNo;
    /** 生产日期（M16-C，SAP HSDAT）：与保质期一起决定失效日期 */
    private LocalDate productionDate;
    /** 失效日期（M16-C，SAP VFDAT）：FEFO 按此排序 */
    private LocalDate expiryDate;
}
