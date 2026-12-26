package com.yichen.inventory.controller;

import com.yichen.common.Result;
import com.yichen.inventory.dto.LedgerReconcileApplyRequest;
import com.yichen.inventory.dto.LedgerReconcileView;
import com.yichen.inventory.service.LedgerReconcileService;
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
 * 库存台账核对与修复（M88）。
 *
 * <p>权限沿用 {@code inv:stock:adjust}（同 {@code InventoryController} 的库存修正）：
 * 本组件做的就是「台账数量/单价的修正」，不新增权限码就不用改路由、手写侧栏菜单、角色授权三处
 * （AGENTS.md 坑 48/49）。页面上它是存货成本页的第三个 tab，也没有新菜单。
 */
@RestController
@RequestMapping("/api/v1/inventory/ledger-reconcile")
@RequiredArgsConstructor
public class LedgerReconcileController {

    private final LedgerReconcileService reconcileService;

    /** 生成核对单（预演落盘）：三合计 + 两两差异 + 逐行差异清单 */
    @PostMapping("/preview")
    @PreAuthorize("hasAuthority('inv:stock:adjust')")
    public Result<LedgerReconcileView> preview() {
        return Result.ok(reconcileService.preview());
    }

    /** 某张核对单（含明细与实时复算的差异） */
    @GetMapping
    @PreAuthorize("hasAuthority('inv:stock:adjust')")
    public Result<LedgerReconcileView> view(@RequestParam Long reconcileId) {
        return Result.ok(reconcileService.view(reconcileId));
    }

    /** 最近一次已纠正的核对单；没有则返回当前实时差异的空壳 */
    @GetMapping("/latest")
    @PreAuthorize("hasAuthority('inv:stock:adjust')")
    public Result<LedgerReconcileView> latest() {
        return Result.ok(reconcileService.latest());
    }

    /** 执行纠正：只改台账，不出凭证、不动总账 */
    @PostMapping("/{id}/apply")
    @PreAuthorize("hasAuthority('inv:stock:adjust')")
    public Result<LedgerReconcileView> apply(@PathVariable Long id,
                                             @RequestBody(required = false) LedgerReconcileApplyRequest request) {
        return Result.ok(reconcileService.apply(id, request == null ? null : request.getLineIds()));
    }

    /** 反做：把纠正前的值写回 */
    @PostMapping("/{id}/rollback")
    @PreAuthorize("hasAuthority('inv:stock:adjust')")
    public Result<LedgerReconcileView> rollback(@PathVariable Long id) {
        return Result.ok(reconcileService.rollback(id));
    }
}
