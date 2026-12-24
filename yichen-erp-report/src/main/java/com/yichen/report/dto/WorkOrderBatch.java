package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** 工单的分批入库明细（M59-A 行展开）：成本重估按流水粒度，所以要把每批列出来。 */
@Data
public class WorkOrderBatch {
    private Long transId;
    private String batchNo;
    private BigDecimal quantity;
    private BigDecimal costAmount;
    private BigDecimal unitCost;
    private LocalDateTime transTime;
}
