package com.yichen.workflow.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/** 单据的审批状态（详情页用，M30） */
@Data
public class ApprovalStateView {

    /** 是否有在途流程（false 时 records 仍可能非空 = 已结束的历史） */
    private boolean running;
    /** 状态：RUNNING / APPROVED / REJECTED / CANCELLED；从未提交过审批为 null */
    private String status;
    private String ruleName;
    private Integer currentStep;
    private Integer totalSteps;
    private BigDecimal amount;
    private String submitterName;
    /** 驳回到单据的原因（= 驳回意见） */
    private String rejectReason;
    private List<ApprovalRecordView> records;
}
