package com.yichen.workflow.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** 我的待办：一条 = 一个待我审批的 Flowable 任务（M30） */
@Data
public class TodoTaskView {

    private String taskId;
    private String bizType;
    private String bizTypeName;
    private Long bizId;
    /** 被审单据号（link.doc_no 冗余，免回查 8 张业务表） */
    private String docNo;
    private String ruleName;
    private Integer currentStep;
    private Integer totalSteps;
    /** 当前步骤名，如「部门主管审批」 */
    private String stepName;
    private BigDecimal amount;
    private String submitterName;
    private LocalDateTime submitTime;
}
