package com.yichen.inventory.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/** 分配批次视图（M59-B）：试算时 docNo/status 为空，应用后回填单号与凭证 */
@Data
public class OverheadAllocationView {
    private Long id;
    private String docNo;
    private String period;
    private String baseType;
    private BigDecimal baseTotal;
    private BigDecimal totalAmount;
    private BigDecimal collectTotal;
    private Integer excludedCount;
    private BigDecimal excludedAmount;
    private BigDecimal glBalance;
    private BigDecimal glDiff;
    private String voucherNo;
    private String status;
    private LocalDateTime createdTime;
    private List<OverheadAllocationLineView> lines;
}
