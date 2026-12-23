package com.yichen.finance.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

/**
 * 会计期间开闭状态（period=yyyy-MM；无行 = 未关账）
 * 反关账只改 status 回 OPEN，不删行，保留「曾经关过」的痕迹。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("fin_period")
public class FinPeriod extends BaseEntity {
    private String period;
    private Long closedBy;
    private LocalDateTime closedTime;
    private Long reopenedBy;
    private LocalDateTime reopenedTime;
    private String reopenReason;

    // ---- M58 关账例外放行留痕（有 WARN 项且放行时才有值；全绿关账四列全 null）
    private String forceReason;
    private Long forceBy;
    private LocalDateTime forceTime;
    /** 放行当时的关账检查清单摘要 JSON */
    private String checkSnapshot;
}
