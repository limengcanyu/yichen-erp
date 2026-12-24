package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 存货跌价计提单详情（M73）。
 */
@Data
public class ImpairmentDocView {

    private Long id;
    private String docNo;
    private String status;
    private String period;
    private LocalDate asOfDate;

    private BigDecimal totalCostAmount;
    private BigDecimal totalNrvAmount;
    private BigDecimal requiredProvision;
    private BigDecimal previousProvision;
    private BigDecimal deltaAmount;

    private Integer itemCount;
    private Integer skippedCount;

    private Long voucherId;
    private String voucherNo;
    private Long postedBy;
    private LocalDateTime postedTime;

    private String remark;
    private LocalDateTime createdTime;

    private List<ImpairmentItemView> items;
}
