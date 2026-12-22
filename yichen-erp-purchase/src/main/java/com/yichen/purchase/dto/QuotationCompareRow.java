package com.yichen.purchase.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 比价行（M49）：同一物料、不同供应商的报价横向对比。
 *
 * <p>按 {@code unitPrice} 升序返回；{@code deliveryDate} 为 NULL 的排最后，
 * 不做分页（同一物料的有效报价通常 2~5 家，设计 §9 Q9）。</p>
 */
@Data
public class QuotationCompareRow {
    private Long quotationId;
    private String docNo;
    private Long supplierId;
    private String supplierCode;
    private String supplierName;
    private LocalDate quotationDate;
    private LocalDate validUntil;
    private Boolean expired;
    /** 本次报价对应的采购数量（供应商按这个量报价，量大价低是常态） */
    private BigDecimal quantity;
    private BigDecimal price;
    private BigDecimal discountRate;
    /** 折后单价——比价的排序键 */
    private BigDecimal unitPrice;
    private LocalDate deliveryDate;
    private String status;
    private String remark;
}
