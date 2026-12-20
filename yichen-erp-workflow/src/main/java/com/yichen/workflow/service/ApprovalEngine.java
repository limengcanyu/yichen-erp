package com.yichen.workflow.service;

import com.yichen.workflow.dto.ApprovalRecordView;
import com.yichen.workflow.dto.ApprovalStateView;
import com.yichen.workflow.dto.TodoTaskView;
import com.yichen.workflow.entity.SysApprovalLink;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * 审批引擎（M30）：单据侧只认这四个动作，不碰 Flowable 的 API。
 *
 * <p>接入范式（见设计文档 §7）：</p>
 * <pre>
 * submit(id):   if (engine.start(BIZ, id, docNo, amount, source)) { 单据置 SUBMITTED } else { 直接 APPROVED }
 * approve(id):  engine.approve(BIZ, id, comment)   // 完成我名下的任务，最后一步由回调落地
 * reject(id):   engine.reject(BIZ, id, comment)
 * close(id):    engine.cancel(BIZ, id, "单据作废")
 * </pre>
 */
public interface ApprovalEngine {

    /**
     * 提交时起流程。
     *
     * @return true = 命中规则、已起流程（调用方把单据置 SUBMITTED，等审批）；
     *         false = 无匹配规则或规则停用（调用方直接落地为 APPROVED，C3）
     */
    boolean start(String bizType, Long bizId, String docNo, BigDecimal amount, String source);

    /** 审批通过：完成当前用户在该单上的待办任务；最后一步会回调业务侧落地 */
    void approve(String bizType, Long bizId, String comment);

    /** 驳回：必填意见，终止整个流程，单据由回调置 REJECTED */
    void reject(String bizType, Long bizId, String comment);

    /** 作废：单据被关闭/删除时清掉在途流程，不回调业务侧（业务侧自己已经在改状态） */
    void cancel(String bizType, Long bizId, String reason);

    /** 在途流程，没有返回 null */
    SysApprovalLink findRunning(String bizType, Long bizId);

    /** 批量取在途流程（列表页一次回填，避免 N+1）；key = bizId */
    Map<Long, SysApprovalLink> runningLinks(String bizType, Collection<Long> bizIds);

    /** 我的待办（已排除自己提交的单，C7） */
    List<TodoTaskView> myTodo(int limit);

    /** 详情页的审批留痕（含当前待办步骤） */
    ApprovalStateView state(String bizType, Long bizId);
}
