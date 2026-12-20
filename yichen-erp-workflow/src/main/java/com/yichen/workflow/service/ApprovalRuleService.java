package com.yichen.workflow.service;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.service.IService;
import com.yichen.workflow.dto.ApprovalRuleRequest;
import com.yichen.workflow.entity.SysApprovalRule;
import com.yichen.workflow.entity.SysApprovalStep;

import java.math.BigDecimal;
import java.util.List;

/** 审批规则（M30）：配置维护 + 提交时的规则匹配 */
public interface ApprovalRuleService extends IService<SysApprovalRule> {

    IPage<SysApprovalRule> page(long pageNum, long pageSize, String keyword, String bizType, String status);

    /** 详情：带步骤链与角色名 */
    SysApprovalRule detail(Long id);

    Long create(ApprovalRuleRequest request);

    void update(Long id, ApprovalRuleRequest request);

    void delete(Long id);

    /** 步骤链（按 step_no 升序，roleCode 已回填） */
    List<SysApprovalStep> stepsOf(Long ruleId);

    /**
     * 匹配命中的规则（含 steps）。
     *
     * <p>排序：来源精确匹配优先于 ALL → priority 升序 → id 升序。都不命中返回 null（= 直接通过）。</p>
     */
    SysApprovalRule match(String bizType, String source, BigDecimal amount);
}
