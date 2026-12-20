package com.yichen.workflow.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/** 审批规则保存请求（M30） */
@Data
public class ApprovalRuleRequest {

    private String name;
    private String bizType;
    /** ALL / MANUAL / EXTERNAL，留空按 ALL */
    private String source;
    /** 区间左闭，留空按 0 */
    private BigDecimal minAmount;
    /** 区间右开，留空 = 无上限 */
    private BigDecimal maxAmount;
    /** 数字小的优先，留空按 100 */
    private Integer priority;
    /** ENABLED / DISABLED，留空按 ENABLED */
    private String status;
    /** 步骤链，顺序即审批顺序 */
    private List<Step> steps;

    @Data
    public static class Step {
        /** 留空时用角色名兜底 */
        private String stepName;
        private Long roleId;
    }
}
