package com.yichen.common.spi;

/**
 * 单据当前审批链的快照（M31，只读投影）。
 *
 * <p>只回答「审批走到哪、为什么被驳回」，不承担流转；权威数据在 workflow 模块的
 * {@code sys_approval_link} 与 Flowable 历史里，本类只是给开放平台等外部调用方看的瘦身版。</p>
 *
 * @param approvalStatus {@code NONE / RUNNING / APPROVED / REJECTED / CANCELLED}；
 *                       <b>NONE 不等于通过</b>——从未起过流程、流程被作废连带取消、审批模块未安装都是 NONE
 * @param ruleName       规则名快照（规则改名/删除后仍可读）
 * @param currentStep    当前步号（审批中为待审步，已结束为落地时的步号）
 * @param totalSteps     这条链共几步
 * @param rejectReason   驳回意见原文（只有 {@code REJECTED} 时有值）
 */
public record ApprovalTraceInfo(String approvalStatus,
                                String ruleName,
                                Integer currentStep,
                                Integer totalSteps,
                                String rejectReason) {
}
