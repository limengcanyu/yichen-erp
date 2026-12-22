package com.yichen.purchase.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 采购报价单请求 DTO（含明细，M49）。
 *
 * <p>定价字段是「供应商原价 + 行折扣率」，与 M48 销售报价同构；本项目采购订单是不含税模型，
 * 所以没有税率字段（设计 §9 Q2）。</p>
 */
@Data
public class PurchaseQuotationRequest {
    private Long supplierId;
    private LocalDate quotationDate;
    /** 有效期至；空 = 长期有效 */
    private LocalDate validUntil;
    /** 账期天数；空 = 转单时用供应商 credit_days */
    private Integer paymentDays;
    /** 可选来源请购单，仅追溯用，不校验存在性 */
    private Long sourceRequisitionId;
    private String sourceRequisitionNo;
    private String remark;
    private List<Item> items;

    @Data
    public static class Item {
        private Long materialId;
        private BigDecimal quantity;
        /** 供应商原价 */
        private BigDecimal price;
        /** 行折扣率 0~100；空 = 0 */
        private BigDecimal discountRate;
        /**
         * 供应商承诺交期；空 = 转单时由 PO 按「订单日期 + 物料采购提前期」推算。
         * <b>不兜底成报价日期</b>——采购侧的交期语义是「货什么时候到」，不是「报价是哪天」（设计 §5-④）。
         */
        private LocalDate deliveryDate;
        private String remark;
    }
}
