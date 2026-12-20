package com.yichen.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 待交销售订单行（MRP 毛需求的需求源）：已审核订单里还有未交量的行。
 *
 * <p>只回未交行——已交完的行不产生需求；订单草稿/被驳回/已关闭同样不回。
 * 行交期为空时退回订单日期并置 dateFallback，调用方不能把「无交期」当「没需求」。
 */
@Data
public class OpenSalesItemView {

    /** 销售订单号 */
    private String orderNo;

    /** 订单明细 id（跨系统追溯用） */
    private Long itemId;

    /** ERP 物料 id（= MES md_material.erp_material_id） */
    private Long materialId;

    private String materialCode;

    private String materialName;

    private String unit;

    /** 订单数量 */
    private BigDecimal orderQty;

    /** 已出库数量 */
    private BigDecimal deliveredQty;

    /** 未交量 = orderQty - deliveredQty */
    private BigDecimal openQty;

    /** 需求日（行交期；为空时取订单日期）——MRP 的需求日，永远是客户要求日 */
    private LocalDate deliveryDate;

    /**
     * 已承诺的交付日（M28，MES 交期承诺回写）；为空表示尚未承诺。
     * 只是对客户的答复依据，**不参与 MRP 需求日**。
     */
    private LocalDate promisedDate;

    /** 交期是否由订单日期兜底得来 */
    private Boolean dateFallback;

    private String customerCode;

    private String customerName;

    /** 行单价（仅追溯用，毛需求不参与金额计算） */
    private BigDecimal price;
}
