package com.yichen.purchase.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/** 委外成品行视图（M60） */
@Data
public class SubcontractItemView {

    private Long id;
    private Integer lineNo;
    private Long materialId;
    private String materialCode;
    private String materialName;
    private BigDecimal quantity;
    private BigDecimal unitPrice;
    private BigDecimal receivedQty;
    private BigDecimal pendingQty;
    private BigDecimal issuedComponentAmount;
    private BigDecimal receivedComponentAmount;
    private List<SubcontractComponentView> components = new ArrayList<>();
}
