package com.yichen.sales.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 承诺行视图（M29）：承诺日预警清单与「承诺逾期/临期」明细共用。
 *
 * <p>{@code status} 只描述**未结案**的行：OVERDUE（承诺日已过还没发）、DUE_SOON（N 天内到期还没发）、
 * OPEN（还早）。已结案的行不进这个清单——它们归达成率统计。
 */
@Data
public class PromiseLineView {

    private Long orderId;
    private String orderNo;
    private LocalDate orderDate;
    private String orderStatus;
    private Long customerId;
    private String customerName;

    private Long orderItemId;
    private Long materialId;
    private String materialCode;
    private String materialName;
    private String unit;

    private BigDecimal quantity;
    private BigDecimal deliveredQty;
    /** 客户要求日（不是我方承诺，只做对照，不参与逾期判定） */
    private LocalDate deliveryDate;
    private LocalDate promisedDate;
    /** 最后一批 APPROVED 出库单的业务日期；未结案通常为 null */
    private LocalDate lastDeliveryDate;

    /** OVERDUE / DUE_SOON / OPEN */
    private String status;
    /**
     * 逾期天数：未结案 = 今天 − 承诺日；已结案 = 最后出库日 − 承诺日。未逾期为 0。
     */
    private int overdueDays;
}
