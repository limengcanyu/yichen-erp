package com.yichen.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 开放平台委外单状态回查（M118）：MES 下发前查「是否已建过」，收货后查「收了多少」，
 * 一个接口两用。头 + 行，行上带 receivedQty。
 */
@Data
public class SubcontractStatusView {

    private String externalNo;
    private String sourceRef;
    private String sourceType;
    private String bizNo;
    private String status;
    private Long supplierId;
    private String supplierName;
    private LocalDate subcontractDate;
    private BigDecimal totalProcessingAmount;
    private List<Item> items = new ArrayList<>();

    @Data
    public static class Item {
        private Integer lineNo;
        private Long materialId;
        private String materialCode;
        private String materialName;
        private BigDecimal quantity;
        private BigDecimal unitPrice;
        private BigDecimal receivedQty;
        /** 待收量 = quantity − receivedQty（M120）：MES 收货前用它做前置校验 */
        private BigDecimal pendingQty;
        /** 组件数（我方供料项数） */
        private Integer componentCount;
        /** 组件明细（M119）：MES 按 materialId 发料，必须知道每项待发量 */
        private List<Component> components = new ArrayList<>();
    }

    @Data
    public static class Component {
        private Integer lineNo;
        private Long materialId;
        private String materialCode;
        private String materialName;
        private BigDecimal qtyPerUnit;
        private BigDecimal requiredQty;
        private BigDecimal issuedQty;
        private BigDecimal pendingQty;
    }
}
