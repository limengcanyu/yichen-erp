package com.yichen.workflow.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.spi.ApprovalTraceInfo;
import com.yichen.common.spi.ApprovalTracePort;
import com.yichen.workflow.entity.SysApprovalLink;
import com.yichen.workflow.mapper.SysApprovalLinkMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.flowable.engine.HistoryService;
import org.flowable.engine.history.HistoricProcessInstance;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 审批链快照的批量回读（M31，给开放平台用）。
 *
 * <p>与 {@code ApprovalEngine#state} 同一份数据、同一段驳回原因口径（{@code DELETE_REASON_} 去前缀），
 * 区别只是这里按 id 批量、只给汇总字段，逐个查 Flowable 任务表在 20 个单号时就是 20 次查询。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ApprovalTracePortImpl implements ApprovalTracePort {

    /** 与 ApprovalEngineImpl.REJECT_PREFIX 保持一致：驳回时 deleteReason 存的是「驳回：<原文>」 */
    private static final String REJECT_PREFIX = "驳回：";

    private final SysApprovalLinkMapper linkMapper;
    private final HistoryService historyService;

    @Override
    public Map<Long, ApprovalTraceInfo> trace(String bizType, List<Long> bizIds) {
        if (!StringUtils.hasText(bizType) || bizIds == null || bizIds.isEmpty()) {
            return Map.of();
        }
        List<Long> wanted = bizIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        if (wanted.isEmpty()) {
            return Map.of();
        }
        List<SysApprovalLink> links = linkMapper.selectList(new LambdaQueryWrapper<SysApprovalLink>()
                .eq(SysApprovalLink::getBizType, bizType)
                .in(SysApprovalLink::getBizId, wanted)
                .orderByAsc(SysApprovalLink::getId));
        if (links.isEmpty()) {
            return Map.of();
        }

        // 一个单可能有多条 link（驳回后重提会新建，M30 C10）：后出现的覆盖前面，即「最新一条」
        Map<Long, SysApprovalLink> latest = new LinkedHashMap<>();
        for (SysApprovalLink link : links) {
            latest.put(link.getBizId(), link);
        }

        Map<String, String> reasons = rejectReasons(latest.values().stream()
                .filter(link -> SysApprovalLink.REJECTED.equals(link.getStatus()))
                .map(SysApprovalLink::getProcessInstanceId)
                .filter(StringUtils::hasText)
                .distinct()
                .toList());

        Map<Long, ApprovalTraceInfo> result = new HashMap<>();
        latest.forEach((bizId, link) -> {
            String reason = SysApprovalLink.REJECTED.equals(link.getStatus())
                    ? stripPrefix(reasons.get(link.getProcessInstanceId())) : null;
            result.put(bizId, new ApprovalTraceInfo(link.getStatus(), link.getRuleName(),
                    link.getCurrentStep(), link.getTotalSteps(), reason));
        });
        return result;
    }

    /** 一次批量取历史流程实例的 deleteReason（驳回原文存在这里，不在我们自己的表里） */
    private Map<String, String> rejectReasons(List<String> processInstanceIds) {
        if (processInstanceIds.isEmpty()) {
            return Map.of();
        }
        Map<String, String> map = new HashMap<>();
        try {
            for (HistoricProcessInstance instance : historyService.createHistoricProcessInstanceQuery()
                    .processInstanceIds(new HashSet<>(processInstanceIds))
                    .list()) {
                if (instance.getDeleteReason() != null) {
                    map.put(instance.getId(), instance.getDeleteReason());
                }
            }
        } catch (RuntimeException e) {
            // 历史查不到不影响「谁、哪一步、什么状态」这些主信息，只是没有原因
            log.warn("批量读取审批驳回原因失败，rejectReason 留空, err={}", e.getMessage());
        }
        return map;
    }

    private String stripPrefix(String deleteReason) {
        if (!StringUtils.hasText(deleteReason)) {
            return null;
        }
        String value = deleteReason.trim();
        return value.startsWith(REJECT_PREFIX) ? value.substring(REJECT_PREFIX.length()) : value;
    }
}
