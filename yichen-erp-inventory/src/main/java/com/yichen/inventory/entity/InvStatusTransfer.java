package com.yichen.inventory.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

/**
 * 库存状态转移单：在非限制 / 质检 / 冻结三种库存之间搬数量（对标 SAP 321/322/343/344）。
 * 一张单只有一个方向（头带 fromStatus / toStatus），明细是「哪个物料、哪个仓、多少数量」。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("inv_status_transfer")
public class InvStatusTransfer extends BaseEntity {
    /** UNRESTRICTED / QC / BLOCKED */
    private String fromStatus;
    private String toStatus;
    private Long auditorId;
    private LocalDateTime auditTime;
}
