package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/** 在外物资明细（M61）：某供应商下、还挂着在外料的具体单据。 */
@Data
public class SubcontractOutsideLine {

    private Long subcontractId;
    private String docNo;
    private LocalDate subcontractDate;
    private String status;

    private BigDecimal issuedAmount = BigDecimal.ZERO;
    private BigDecimal receivedComponentAmount = BigDecimal.ZERO;
    private BigDecimal returnedAmount = BigDecimal.ZERO;
    private BigDecimal outsideAmount = BigDecimal.ZERO;

    private LocalDate lastMoveDate;
    private Integer daysOutside;
    /** 已关单但仍有在外料 */
    private boolean closedWithOutside;
}
