package com.yichen.inventory.controller;

import com.yichen.common.Result;
import com.yichen.inventory.dto.CostVarianceCloseRequest;
import com.yichen.inventory.dto.CostVarianceCloseView;
import com.yichen.inventory.service.CostVarianceCloseService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 生产成本差异期末结转（M87）。
 *
 * <p>权限沿用 {@code fin:period}（同 {@link OverheadController}）：不新增权限码就不用改路由、
 * 手写侧栏菜单、角色授权三处（AGENTS.md 坑 49 / 设计 D13）。
 */
@RestController
@RequestMapping("/api/v1/finance/production/variance-close")
@RequiredArgsConstructor
public class CostVarianceCloseController {

    private final CostVarianceCloseService varianceCloseService;

    /** 试算：5002 余额 + 每个批次摊多少、进存货/销售成本各多少（不落库） */
    @PostMapping("/preview")
    @PreAuthorize("hasAuthority('fin:period')")
    public Result<CostVarianceCloseView> preview(@RequestBody CostVarianceCloseRequest request) {
        return Result.ok(varianceCloseService.preview(request.getPeriod()));
    }

    /** 结转：逐批重估把 5002 摊平（在库改 1405、已销进 6401） */
    @PostMapping
    @PreAuthorize("hasAuthority('fin:period')")
    public Result<CostVarianceCloseView> close(@RequestBody CostVarianceCloseRequest request) {
        return Result.ok(varianceCloseService.close(request.getPeriod(),
                Boolean.TRUE.equals(request.getForce()), request.getForceReason()));
    }

    /** 反做：逐批设回原目标，差异自动回到 5002 */
    @PostMapping("/rollback")
    @PreAuthorize("hasAuthority('fin:period')")
    public Result<CostVarianceCloseView> rollback(@RequestBody CostVarianceCloseRequest request) {
        return Result.ok(varianceCloseService.rollback(request.getPeriod()));
    }

    /** 某期间的结转单（含明细）；没有则返回试算壳视图 */
    @GetMapping
    @PreAuthorize("hasAuthority('fin:period')")
    public Result<CostVarianceCloseView> view(@RequestParam String period) {
        return Result.ok(varianceCloseService.view(period));
    }
}
