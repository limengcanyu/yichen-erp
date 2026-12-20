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
 * 审批引擎（M30）：单据侧只认这几个动作，不碰 Flowable 的 API。
 *
 * <p>接入范式（两种形状，见设计文档 §7.2）：</p>
 * <pre>
 * ① 有独立 submit 的单据（PR/PO/SO）
 *    submit(id):   单据置 SUBMITTED → engine.start(...)；返回值不用管，
 *                  没规则时引擎啥也不做，单据就停在 SUBMITTED 等有 audit 权限的人点「通过」
 *    approve(id):  在途流程非空 → engine.approve(...)；否则 markApproved(id)（老路径）
 *    reject(id):   在途流程非空 → engine.reject(...)；否则 markRejected(id, comment)
 * ② 只有 DRAFT→APPROVED 一跳的单据（入库/出库/盘点/调拨/状态转移）
 *    approve(id):  在途流程非空 → engine.approve(...)
 *                  否则 engine.start(...) 为 true 就把单据置 SUBMITTED（首次点审核＝发起）
 *                  start 返回 false 或单据本来就不是 DRAFT → markApproved(id)（老路径）
 * close(id):        engine.cancel(BIZ, id, "单据作废")
 * </pre>
 */
public interface ApprovalEngine {

    /**
     * 提交时起流程（幂等：同一单据已有在途流程时沿用，不重复起）。
     *
     * @return true = 命中规则、已起流程（调用方把单据置 SUBMITTED，等审批）；
     *         false = 无匹配规则或规则全部停用（引擎不起流程、不建 link；调用方按自己的
     *         老链路处理：有独立 submit 的单据就停在 SUBMITTED 等人审，只有一跳的单据直接落地）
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
