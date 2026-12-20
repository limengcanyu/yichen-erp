package com.yichen.workflow.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 单据 ↔ Flowable 流程实例的桥（M30，V41）。
 *
 * <p>{@code status} 用 BaseEntity：`RUNNING` / `APPROVED` / `REJECTED` / `CANCELLED`。
 * 实例、任务、历史、意见都在 Flowable 的 `ACT_*` 表里，这张表只存流程给不了的两件事：
 * ① 一张单同时只能有一个在途流程（部分唯一索引）；② 按单据秒查实例与快照。</p>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("sys_approval_link")
public class SysApprovalLink extends BaseEntity {

    public static final String RUNNING = "RUNNING";
    public static final String APPROVED = "APPROVED";
    public static final String REJECTED = "REJECTED";
    public static final String CANCELLED = "CANCELLED";

    private String bizType;

    private Long bizId;

    /** Flowable ACT_RU_EXECUTION.PROC_INST_ID_ */
    private String processInstanceId;

    /** 部署时用的流程定义 key（含步骤链签名） */
    private String definitionKey;

    private Long ruleId;

    /** 规则名快照 */
    private String ruleName;

    private Integer totalSteps;

    /** 冗余的当前步号（列表页批量展示，避免逐行查 Flowable） */
    private Integer currentStep;

    /** 提交时金额快照 */
    private BigDecimal amount;

    /** MANUAL / EXTERNAL */
    private String source;

    private Long submitterId;

    /** 提交人名称快照 */
    private String submitterName;

    private LocalDateTime endTime;
}
