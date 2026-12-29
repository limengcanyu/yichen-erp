package com.yichen.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 开放平台委外加工单推送结果（M118） */
@Data
public class SubcontractWriteResponse {

    /** ERP 委外单号 SC... */
    private String bizNo;

    private String externalNo;

    private String sourceRef;

    /** 建单后已提交，正常为 SUBMITTED；已进入审批则 APPROVED */
    private String status;

    private Integer lineCount;

    /** 加工费合计 = Σ(数量 × 单价) */
    private BigDecimal totalProcessingAmount;

    /** 命中幂等键或业务键时为 true，表示这次没有新建单据 */
    private Boolean idempotent;
}
