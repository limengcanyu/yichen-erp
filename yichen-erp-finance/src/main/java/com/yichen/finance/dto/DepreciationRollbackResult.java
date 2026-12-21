package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 反计提结果（M39）：逻辑删除该期折旧行与折旧凭证，累计折旧回滚。
 */
@Data
public class DepreciationRollbackResult {
    private String period;
    private int assetCount;
    /** 冲回金额合计 */
    private BigDecimal totalAmount;
    /** 被逻辑删除的凭证号 */
    private String voucherNo;
}
