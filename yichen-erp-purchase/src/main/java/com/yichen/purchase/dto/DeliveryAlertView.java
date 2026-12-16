package com.yichen.purchase.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 采购到货提醒（行级）：逾期未到 / N 日内到期。
 * 工作台卡片与催货清单共用，不用再为每个场景单独算一遍。
 */
@Data
public class DeliveryAlertView {

    private Long orderId;
    private String orderNo;
    private Long supplierId;
    private String supplierName;
    private LocalDate deliveryDate;

    /** OVERDUE 逾期未到 / DUE_SOON N 日内到期 */
    private String alertStatus;

    /** 交期距今天数：逾期为正（已过 N 天），未到期为负 */
    private Integer daysDiff;

    private Long materialId;
    private String materialCode;
    private String materialName;
    private BigDecimal quantity;
    private BigDecimal receivedQty;
    private BigDecimal openQty;
}
