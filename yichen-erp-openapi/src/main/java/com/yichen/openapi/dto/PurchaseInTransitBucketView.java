package com.yichen.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 某物料某个到货日的采购在途（M24-F，MES 侧按需求日分档抵减）。
 *
 * <p>{@code dueDate} 为 null 表示这一笔没有交期（历史 PO/PR 或手工急件），
 * 调用方必须把它归到「无日期供给」（抵所有需求行），不能当「无限远」。
 */
@Data
public class PurchaseInTransitBucketView {

    private Long materialId;

    /** 到货日：PO 行 / PR 行的 delivery_date；null = 未指定 */
    private LocalDate dueDate;

    /** 该日未收货的采购订单量（quantity - received_qty） */
    private BigDecimal purchaseOrderQty;

    /** 该日未转单的请购单量（quantity - converted_qty） */
    private BigDecimal requisitionQty;

    /** 该日合计 = 上两项相加 */
    private BigDecimal qty;
}
