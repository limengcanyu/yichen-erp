package com.yichen.workflow.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.common.spi.ApprovalBizType;
import com.yichen.common.spi.ApprovalRolePort;
import com.yichen.common.spi.RoleRef;
import com.yichen.workflow.dto.ApprovalRuleRequest;
import com.yichen.workflow.entity.SysApprovalRule;
import com.yichen.workflow.service.ApprovalRuleService;
import com.yichen.workflow.support.ApprovalSupport;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 审批规则维护（M30）：系统管理 → 审批规则
 */
@RestController
@RequestMapping("/api/v1/workflow/rules")
@RequiredArgsConstructor
public class ApprovalRuleController {

    private final ApprovalRuleService ruleService;
    private final ApprovalRolePort rolePort;

    @GetMapping
    @PreAuthorize("hasAuthority('sys:approval')")
    public Result<IPage<SysApprovalRule>> list(@RequestParam(defaultValue = "1") long pageNum,
                                               @RequestParam(defaultValue = "20") long pageSize,
                                               @RequestParam(required = false) String keyword,
                                               @RequestParam(required = false) String bizType,
                                               @RequestParam(required = false) String status) {
        return Result.ok(ruleService.page(pageNum, pageSize, keyword, bizType, status));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('sys:approval')")
    public Result<SysApprovalRule> detail(@PathVariable Long id) {
        return Result.ok(ruleService.detail(id));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('sys:approval')")
    public Result<Long> create(@RequestBody ApprovalRuleRequest request) {
        return Result.ok(ruleService.create(request));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('sys:approval')")
    public Result<Void> update(@PathVariable Long id, @RequestBody ApprovalRuleRequest request) {
        ruleService.update(id, request);
        return Result.ok();
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('sys:approval')")
    public Result<Void> delete(@PathVariable Long id) {
        ruleService.delete(id);
        return Result.ok();
    }

    /** 表单下拉：单据类型 / 来源 / 角色 */
    @GetMapping("/options")
    @PreAuthorize("hasAuthority('sys:approval')")
    public Result<Map<String, Object>> options() {
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("bizTypes", ApprovalSupport.bizTypeOptions());
        options.put("sources", List.of(
                Map.of("value", ApprovalBizType.SOURCE_ALL, "label", "全部来源"),
                Map.of("value", ApprovalBizType.SOURCE_MANUAL, "label", "仅人工建单"),
                Map.of("value", ApprovalBizType.SOURCE_EXTERNAL, "label", "仅外部推送")));
        options.put("roles", rolePort.findAll().stream()
                .map(role -> Map.of("value", role.id(), "label", roleLabel(role), "code", role.code()))
                .collect(Collectors.toList()));
        return Result.ok(options);
    }

    private String roleLabel(RoleRef role) {
        return role.name() == null ? role.code() : role.name() + "（" + role.code() + "）";
    }
}
