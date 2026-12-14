package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 应收/应付创建请求（由业务审核自动触发）
 */
@Data
public class ArapCreateRequest {
    private Long partnerId;
    private String bizType;
    private Long bizId;
    private String bizNo;
    private BigDecimal amount;
    private LocalDate dueDate;
    private String remark;
}
