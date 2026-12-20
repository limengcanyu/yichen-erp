package com.yichen.common.spi;

/**
 * 单据侧对审批结果的落地回调（M30 审批流）。
 *
 * <p>方向说明：workflow 不能依赖 purchase / sales / inventory，所以单据状态由业务模块自己改。
 * 业务模块实现本接口并注册为 Spring Bean，{@code ApprovalCallbackRegistry} 在流程走到终点时回调。</p>
 *
 * <p><b>{@link #onApproved} 抛异常必须让整个审批回滚</b>：审批通过与单据落地是同一个事务，
 * 落地失败（如销售出库库存不足）时任务要保持待办，不能出现"流程已结束、单据还是 SUBMITTED"。</p>
 */
public interface ApprovalCallback {

    /** 与 {@link ApprovalBizType} 中的常量对应 */
    String bizType();

    /**
     * 全部步骤通过后落地：把单据从 SUBMITTED 推到 APPROVED 并记审核人。
     * 这就是改造前 {@code approve(id)} 的原有方法体。
     */
    void onApproved(Long bizId);

    /** 任一步驳回后落地：单据转 REJECTED。{@code comment} 是驳回意见（必填） */
    void onRejected(Long bizId, String comment);
}
