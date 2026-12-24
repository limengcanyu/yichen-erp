package com.yichen.inventory.controller;

import com.yichen.common.Result;
import com.yichen.inventory.dto.OverheadAllocationRequest;
import com.yichen.inventory.dto.OverheadAllocationView;
import com.yichen.inventory.dto.OverheadPeriodView;
import com.yichen.inventory.dto.OverheadSaveRequest;
import com.yichen.inventory.service.OverheadService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 制造费用归集与分配（M59-B）。
 *
 * <p>权限沿用 {@code fin:period}（财务主管的月末动作）——不新增权限码就不用改路由、手写侧栏菜单
 * 和角色授权三处（AGENTS.md 坑 49 / 设计 D13）。
 */
@RestController
@RequestMapping("/api/v1/finance/overhead")
@RequiredArgsConstructor
public class OverheadController {

    private final OverheadService overheadService;

    /** 某期间的归集单 + 分配状态 + 5101 余额对照 */
    @GetMapping("/period")
    @PreAuthorize("hasAuthority('fin:period')")
    public Result<OverheadPeriodView> period(@RequestParam String period) {
        return Result.ok(overheadService.view(period));
    }

    /** 保存归集单（草稿，全量替换明细） */
    @PostMapping("/period")
    @PreAuthorize("hasAuthority('fin:period')")
    public Result<OverheadPeriodView> save(@RequestBody OverheadSaveRequest request) {
        return Result.ok(overheadService.save(request));
    }

    /** 过账：借 5101 / 贷 明细科目 */
    @PostMapping("/period/{id}/post")
    @PreAuthorize("hasAuthority('fin:period')")
    public Result<OverheadPeriodView> post(@PathVariable Long id) {
        return Result.ok(overheadService.post(id));
    }

    /** 红冲归集单（有分配时先反分配） */
    @PostMapping("/period/{id}/reverse")
    @PreAuthorize("hasAuthority('fin:period')")
    public Result<OverheadPeriodView> reverse(@PathVariable Long id) {
        return Result.ok(overheadService.reverse(id));
    }

    /** 试算：每条入库流水的基数与分摊额（不落库） */
    @PostMapping("/allocation/preview")
    @PreAuthorize("hasAuthority('fin:period')")
    public Result<OverheadAllocationView> preview(@RequestBody OverheadAllocationRequest request) {
        return Result.ok(overheadService.preview(request));
    }

    /** 应用分配：逐入库流水重估 + 借 5002 / 贷 5101 */
    @PostMapping("/allocation")
    @PreAuthorize("hasAuthority('fin:period')")
    public Result<OverheadAllocationView> apply(@RequestBody OverheadAllocationRequest request) {
        return Result.ok(overheadService.apply(request));
    }

    /** 反分配：逐流水回退 + 冲销分配凭证 */
    @PostMapping("/allocation/{id}/reverse")
    @PreAuthorize("hasAuthority('fin:period')")
    public Result<OverheadAllocationView> reverseAllocation(@PathVariable Long id) {
        return Result.ok(overheadService.reverseAllocation(id));
    }

    /** 某期间最新分配批次（含明细）；没有则 data 为 null */
    @GetMapping("/allocation")
    @PreAuthorize("hasAuthority('fin:period')")
    public Result<OverheadAllocationView> latestAllocation(@RequestParam String period) {
        return Result.ok(overheadService.latestAllocationView(period));
    }
}
