package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** 库龄分层里的一段（M72）：同一入库批次被后续出库按 FIFO 消耗后剩下的一块 */
@Data
public class AgingLayer {
    /** 入库时间；{@code null} 表示「无入库日期」层（台账比流水多出来的量，见设计 D2） */
    private LocalDateTime inTime;
    private BigDecimal qty;
    /** 层龄天数；{@code null} 表示无入库日期 */
    private Long ageDays;
    /** 档位：0-30 / 31-60 / 61-90 / 91-180 / 180+ / NO_DATE */
    private String bucket;
    /** 来源单号（入库那张单），无入库日期时为 null */
    private String bizNo;
}
