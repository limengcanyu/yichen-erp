package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** 反查（客户 → 序列号）结果行 */
@Data
public class SerialSearchRow {

    private String serialNo;
    private Long materialId;
    private String materialCode;
    private String materialName;
    private String docNo;
    private LocalDateTime transTime;
    private BigDecimal quantity;
    private Long customerId;
    private String customerName;
}
