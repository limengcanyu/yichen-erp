package com.yichen.inventory.controller;

import com.yichen.common.Result;
import com.yichen.inventory.dto.RevaluationReconcileView;
import com.yichen.inventory.dto.RevaluationRepairResult;
import com.yichen.inventory.service.CostRevaluationReconcileService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 成本重估两侧对照与补账（M129，见 {@code docs/revaluation-repair-design.md}）。
 *
 * <p>权限沿用 {@code fin:period}（同 {@link CostVarianceCloseController}）：
 * 不新增权限码就不用改路由、手写侧栏菜单、角色授权三处（AGENTS.md 坑 49）。
 */
@RestController
@RequestMapping("/api/v1/finance/production/revaluation")
@RequiredArgsConstructor
public class CostRevaluationReconcileController {

    private final CostRevaluationReconcileService reconcileService;

    /** 三方对照（只读）：单应记 / 流水已落 / 凭证 5002 净额 + 三类缺口清单 */
    @GetMapping("/reconcile")
    @PreAuthorize("hasAuthority('fin:period')")
    public Result<RevaluationReconcileView> reconcile(@RequestParam String period) {
        return Result.ok(reconcileService.reconcile(period));
    }

    /** 动作一：给「部分出库」单补 COST_REALIZED 流水（幂等，可重复执行） */
    @PostMapping("/repair-flows")
    @PreAuthorize("hasAuthority('fin:period')")
    public Result<RevaluationRepairResult> repairFlows(@RequestParam String period) {
        return Result.ok(reconcileService.repairFlows(period));
    }

    /** 动作二：补缺凭证 + 补「对方科目订正」凭证（不删不改原凭证） */
    @PostMapping("/repair-vouchers")
    @PreAuthorize("hasAuthority('fin:period')")
    public Result<RevaluationRepairResult> repairVouchers(@RequestParam String period) {
        return Result.ok(reconcileService.repairVouchers(period));
    }
}
