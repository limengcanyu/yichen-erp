package com.yichen.workflow.dto;

import lombok.Data;

import java.time.LocalDateTime;

/** 审批留痕的一条：已完成的一步，或当前待办的一步（M30） */
@Data
public class ApprovalRecordView {

    /** 通过的步骤 */
    public static final String ACTION_APPROVED = "APPROVED";
    /** 驳回的那一步 */
    public static final String ACTION_REJECTED = "REJECTED";
    /** 单据作废导致流程中断 */
    public static final String ACTION_CANCELLED = "CANCELLED";
    /** 还在等审批 */
    public static final String ACTION_PENDING = "PENDING";

    private Integer stepNo;
    private String stepName;
    /** 审批人（待办时为空） */
    private String operatorName;
    private String action;
    /** 审批意见；驳回时必有 */
    private String comment;
    private LocalDateTime time;
}
