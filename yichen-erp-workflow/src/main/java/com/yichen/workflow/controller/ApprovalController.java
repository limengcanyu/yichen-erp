package com.yichen.workflow.controller;

import com.yichen.common.Result;
import com.yichen.workflow.dto.ApprovalStateView;
import com.yichen.workflow.dto.TodoTaskView;
import com.yichen.workflow.service.ApprovalEngine;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 审批动作与待办箱（M30）。
 *
 * <p>这里<b>不写死权限码</b>：审批权限随单据类型而变（purchase:order:audit / sales:order:audit …），
 * 而且要叠加「属于当前步骤的角色」，由 {@code ApprovalEngine} 在事务内校验并给出 10003。
 * 待办箱本身对登录用户开放（有哪类单据的审批权限才看得到哪类）。</p>
 */
@RestController
@RequestMapping("/api/v1/workflow")
@RequiredArgsConstructor
public class ApprovalController {

    private final ApprovalEngine engine;

    /** 我的待办：顶栏铃铛与待办页共用 */
    @GetMapping("/todo")
    @PreAuthorize("isAuthenticated()")
    public Result<List<TodoTaskView>> todo(@RequestParam(defaultValue = "50") int limit) {
        return Result.ok(engine.myTodo(limit));
    }

    /** 单据的审批留痕（详情抽屉用） */
    @GetMapping("/{bizType}/{bizId}/state")
    @PreAuthorize("isAuthenticated()")
    public Result<ApprovalStateView> state(@PathVariable String bizType, @PathVariable Long bizId) {
        return Result.ok(engine.state(bizType, bizId));
    }

    @PostMapping("/{bizType}/{bizId}/approve")
    @PreAuthorize("isAuthenticated()")
    public Result<Void> approve(@PathVariable String bizType, @PathVariable Long bizId,
                                @RequestBody(required = false) CommentRequest request) {
        engine.approve(bizType, bizId, request == null ? null : request.getComment());
        return Result.ok();
    }

    @PostMapping("/{bizType}/{bizId}/reject")
    @PreAuthorize("isAuthenticated()")
    public Result<Void> reject(@PathVariable String bizType, @PathVariable Long bizId,
                               @RequestBody CommentRequest request) {
        engine.reject(bizType, bizId, request.getComment());
        return Result.ok();
    }

    /** 意见体：通过可不填，驳回必填 */
    @Data
    public static class CommentRequest {
        private String comment;
    }
}
