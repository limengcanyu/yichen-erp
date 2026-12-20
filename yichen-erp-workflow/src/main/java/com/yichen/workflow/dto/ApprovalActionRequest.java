package com.yichen.workflow.dto;

import lombok.Data;

/**
 * 审批动作的请求体（M30）：驳回必填意见，通过可留空。
 *
 * <p>各单据 Controller 的 {@code POST /{id}/reject} 直接复用本类，
 * 避免每个模块各写一个只有 comment 一个字段的 DTO。</p>
 */
@Data
public class ApprovalActionRequest {

    /** 审批意见；驳回时必填（设计文档 C8） */
    private String comment;
}
