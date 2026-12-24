package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** 序列号时间线的一行（一条库存流水） */
@Data
public class SerialTraceEvent {

    private Long flowId;
    private Long materialId;
    private LocalDateTime transTime;
    private String transType;
    private String transTypeName;
    private String bizType;
    private String bizNo;
    private Long bizId;
    private Long warehouseId;
    private String warehouseName;
    private BigDecimal quantity;
    private BigDecimal costAmount;
    /** 单位成本（成本金额 ÷ 数量，除尽为止） */
    private BigDecimal unitCost;
    /** 往来单位：销售出库给客户名、采购入库给供应商名，其它为空 */
    private String partnerName;
    private String remark;
}
