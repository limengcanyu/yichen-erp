package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 工单成本表一行（M59-A）：一张工单的一个产出成品。
 *
 * <p>{@code actualCost} = 入账金额 + 重估差额；{@code unitCost} = 实际成本 ÷ 完工数量。
 * {@code roundingDiff} 是「入账金额 − 三项分项之和」的尾差（单价四舍五入造成，正常在几分钱内）。
 * {@code componentMissing=true} 表示这张工单没有分项（V63 之前的老流水或 MES 没归集），
 * 此时材料/人工/费用显示「-」而不是 ¥0.00。
 */
@Data
public class WorkOrderCostRow {
    private String workOrderNo;
    private Long materialId;
    private String materialCode;
    private String materialName;
    private BigDecimal quantity;
    private BigDecimal materialCost;
    private BigDecimal laborCost;
    private BigDecimal overheadCost;
    private Integer laborMinutes;
    private BigDecimal roundingDiff;
    private BigDecimal adjustAmount;
    private Integer adjustCount;
    private BigDecimal actualCost;
    private BigDecimal unitCost;
    private BigDecimal returnQty;
    private BigDecimal returnAmount;
    private boolean componentMissing;
    /** 异常：料工费全为 0 却有完工数量（MES 没归集成本，账上的单价是暂估价） */
    private boolean abnormal;
    private LocalDateTime firstTime;
    private LocalDateTime lastTime;
}
