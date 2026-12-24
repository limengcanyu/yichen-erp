package com.yichen.base.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 「某物料在某仓还有量的序列号」选择器视图（M67）。
 *
 * <p>比 {@code options} 多带金额与日期：MES 领料选号弹窗要让仓管核对「这一件是什么时候进的、成本多少」，
 * 只给一串号等于让人盲选。数量恒为 1（序列号就是 qty=1 的批次桶），仍是照实查，不写死。
 */
@Data
public class SerialAvailableView {

    private String serialNo;

    private BigDecimal quantity;

    private BigDecimal costPrice;

    private LocalDate productionDate;

    private LocalDate warrantyEnd;

    /** NONE / PENDING / PASSED / FAILED */
    private String inspectionStatus;
}
