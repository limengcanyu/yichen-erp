package com.yichen.finance.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 记账凭证头（POSTED 已记账 / VOID 已冲销）
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("fin_voucher")
public class FinVoucher extends BaseEntity {
    private LocalDate voucherDate;
    private String bizType;
    private Long bizId;
    private String bizNo;
    private BigDecimal totalDebit;
    private BigDecimal totalCredit;
    private Long auditorId;
    private LocalDateTime auditTime;
}
