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
}
