package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 材料成本差异分摊单视图（M105）：列表用。带上凭证号，财务不点进去也能对账。
 */
@Data
public class PriceDiffAllocView {

    private Long id;
    private String docNo;
    private String period;
    private LocalDate toDate;
    /** 分摊前 1404 余额（借正贷负） */
    private BigDecimal diffBalance;
    private BigDecimal allocRate;
    private BigDecimal allocAmount;
    private Long voucherId;
    private String voucherNo;
    private String status;
    private String reversedVoucherNo;
    private LocalDate reversedDate;
    private String remark;
    private LocalDateTime createdTime;
}
