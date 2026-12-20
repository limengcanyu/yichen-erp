package com.yichen.workflow.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.spi.ApprovalRoleUsagePort;
import com.yichen.workflow.entity.SysApprovalRule;
import com.yichen.workflow.entity.SysApprovalStep;
import com.yichen.workflow.mapper.SysApprovalRuleMapper;
import com.yichen.workflow.mapper.SysApprovalStepMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.stream.Collectors;

/**
 * 「这个角色还被哪些审批规则当作审批人」（M30）。
 *
 * <p>system 删角色前用 {@code ObjectProvider} 可选注入本实现来拦一下：规则里存的是 roleId，
 * 角色被删后规则仍在，提交时会因"角色已被删除"失败——那时代价已经从「删不掉一个角色」变成「单据提交不了」。</p>
 */
@Service
@RequiredArgsConstructor
public class ApprovalRoleUsagePortImpl implements ApprovalRoleUsagePort {

    private static final int MAX_DESCRIBE = 3;

    private final SysApprovalStepMapper stepMapper;
    private final SysApprovalRuleMapper ruleMapper;

    @Override
    public long countRuleReference(Long roleId) {
        return relatedRules(roleId).size();
    }

    @Override
    public String describeRuleReference(Long roleId) {
        List<SysApprovalRule> rules = relatedRules(roleId);
        String names = rules.stream().limit(MAX_DESCRIBE).map(SysApprovalRule::getName)
                .collect(Collectors.joining("、"));
        return rules.size() > MAX_DESCRIBE ? names + " 等 " + rules.size() + " 条规则" : names;
    }

    /** 步骤里引用了该角色的规则（含停用的：停用规则随时会被启用，启用后同样会失效） */
    private List<SysApprovalRule> relatedRules(Long roleId) {
        if (roleId == null) {
            return List.of();
        }
        List<Long> ruleIds = stepMapper.selectList(new LambdaQueryWrapper<SysApprovalStep>()
                        .eq(SysApprovalStep::getRoleId, roleId))
                .stream().map(SysApprovalStep::getRuleId).distinct().toList();
        if (ruleIds.isEmpty()) {
            return List.of();
        }
        return ruleMapper.selectBatchIds(ruleIds);
    }
}
