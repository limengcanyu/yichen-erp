package com.yichen.common.spi;

import java.util.List;
import java.util.Map;

/**
 * 批量回读单据的审批链快照（M31）。
 *
 * <p>由 workflow 模块实现，openapi 等外部读接口用 {@code ObjectProvider} 可选注入：
 * 审批模块没装时字段留空（{@code approvalStatus = NONE}），<b>不能让开放接口 500</b>。
 * 业务模块之间不互相依赖，所以端口放在 common。</p>
 */
public interface ApprovalTracePort {

    /** 未进入审批链（含审批模块未安装） */
    String NONE = "NONE";

    /**
     * @param bizType 单据类型（{@link ApprovalBizType}）
     * @param bizIds  单据 id（同一次调用只查一个类型）
     * @return bizId → 快照；没有任何 link 的单据不出现在结果里（调用方按 NONE 处理）
     */
    Map<Long, ApprovalTraceInfo> trace(String bizType, List<Long> bizIds);
}
