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
        /** 已发料成本（M124）：{@code pur_subcontract_item.issued_component_amount}，1408 上这一行挂的金额 */
        private BigDecimal issuedAmount;
        /** 已退数量（M121）：委外退货累计退回的组件量 */
        private BigDecimal returnedQty;
        /** 可退数量（M121）：已发 − 已退 − 按收货比例消耗，与退料校验同一口径 */
        private BigDecimal returnableQty;
        private BigDecimal pendingQty;
    }
}
