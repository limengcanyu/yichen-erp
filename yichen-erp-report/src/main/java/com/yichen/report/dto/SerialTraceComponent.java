package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 工单用料行（追溯用：同工单范围内投了哪些料/批次） */
@Data
public class SerialTraceComponent {

    private Long materialId;
    private String materialCode;
    private String materialName;
    /** 批次号；该料按序列号管理时这里就是序列号清单 */
    private String batchNo;
    private BigDecimal quantity;
}
