package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 会计期间列表行：期间本身的开关状态 + 该期间的凭证数/借贷合计
 */
@Data
public class PeriodView {
    private String period;
    private String status;
    private Long voucherCount;
    private BigDecimal debitTotal;
    private BigDecimal creditTotal;
    private Long closedBy;
    private LocalDateTime closedTime;
    private String reopenReason;
    /** 是否可反关账（只有最近一个已关期间可以，见设计 §3-C7） */
    private Boolean canReopen;
    /** 结转损益状态：NONE 未结转 / POSTED 已结转 / VOID 已冲销（占位，需反结转才能重结） */
    private String closingStatus = "NONE";
    private String closingVoucherNo;
    /** 关账例外放行原因（M58）：有值说明这次关账是「带例外签过字」的 */
    private String forceReason;
    private Long forceBy;
    private LocalDateTime forceTime;
}
