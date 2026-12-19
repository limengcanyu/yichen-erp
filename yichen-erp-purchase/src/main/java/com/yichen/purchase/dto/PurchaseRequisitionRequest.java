package com.yichen.purchase.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/** 请购单创建/编辑入参（整单覆盖行） */
@Data
public class PurchaseRequisitionRequest {

    private LocalDate requestDate;

    /** MES 推送时由开放平台写入，人工建单强制 MANUAL */
    private String sourceType;

    private String externalNo;

    private String remark;

    private List<Item> items;

    @Data
    public static class Item {
        private Long materialId;
        private BigDecimal quantity;
        /** 需求到货日（可空）：留空 = 未指定，MRP 侧按无日期供给 */
        private java.time.LocalDate deliveryDate;
        private BigDecimal price;
        private String remark;
    }
}
