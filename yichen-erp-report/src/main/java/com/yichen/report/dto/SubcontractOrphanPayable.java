package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 找不到收货单的委外加工费应付（M62 体检项二）：删单残留或 bizId 写错。 */
@Data
public class SubcontractOrphanPayable {

    private Long payableId;
    private String payableNo;
    private Long bizId;
    private BigDecimal amount;
}
