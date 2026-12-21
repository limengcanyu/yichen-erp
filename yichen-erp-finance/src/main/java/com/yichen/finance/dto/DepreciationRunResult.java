package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 月度折旧计提结果（M39）。
 * <p>三种「跳过」必须分开计数，否则用户看不出「为什么只提了 3 台」：
 * 已提满、本期已提过（幂等）、启用日期晚于期间末。
 */
@Data
public class DepreciationRunResult {
    /** 期间 yyyy-MM */
    private String period;
    /** 本期实际计提台数 */
    private int assetCount;
    /** 本期计提金额合计 */
    private BigDecimal totalAmount;
    /** 折旧凭证号（0 台时为空） */
    private String voucherNo;
    private Long voucherId;
    /** 已提满（账面已等于残值）跳过台数 */
    private int skippedFullyDepreciated;
    /** 本期已有折旧行（重复计提，幂等）跳过台数 */
    private int skippedAlreadyDone;
    /** 启用日期晚于期间末（尚未开始计提）跳过台数 */
    private int skippedNotStarted;
}
