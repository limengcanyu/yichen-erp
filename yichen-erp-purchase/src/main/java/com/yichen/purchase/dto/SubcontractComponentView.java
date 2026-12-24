package com.yichen.purchase.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 委外组件行视图（M60）：pendingQty 可发量、returnableQty 可退量都在服务端算好 */
@Data
public class SubcontractComponentView {

    private Long id;
    private Long itemId;
    private Integer lineNo;
    private Long materialId;
    private String materialCode;
    private String materialName;
    private BigDecimal qtyPerUnit;
    private BigDecimal requiredQty;
    private BigDecimal issuedQty;
    private BigDecimal returnedQty;
    private BigDecimal pendingQty;
    private BigDecimal returnableQty;
    /** 已发料成本（1408 上这一行挂的金额） */
    private BigDecimal issuedAmount;
}
