package com.yichen.finance.controller;

import com.yichen.common.Result;
import com.yichen.finance.dto.PriceDiffAllocPreview;
import com.yichen.finance.dto.PriceDiffAllocRequest;
import com.yichen.finance.dto.PriceDiffAllocView;
import com.yichen.finance.service.PriceDiffAllocService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 材料成本差异期末分摊（M105）。
 *
 * <p>权限复用 {@code fin:period}：入口就挂在「会计期间」页（{@code views/finance/Period.vue}），
 * 不新增权限码/路由/侧栏菜单（AGENTS 坑 49 的三处同改，一次避开）。
 */
@RestController
@RequestMapping("/api/v1/finance/price-diff-alloc")
@RequiredArgsConstructor
public class PriceDiffAllocController {

    private final PriceDiffAllocService service;

    /** 只读预览：三个取数 + 已消耗比 + 预计结转额 */
    @GetMapping("/preview")
    @PreAuthorize("hasAuthority('fin:period')")
    public Result<PriceDiffAllocPreview> preview(@RequestParam String period) {
        return Result.ok(service.preview(period));
    }

    /** 执行分摊：一期最多一张有效单，重复调用返回 30002 */
    @PostMapping
    @PreAuthorize("hasAuthority('fin:period')")
    public Result<PriceDiffAllocView> allocate(@RequestBody PriceDiffAllocRequest req) {
        return Result.ok(service.allocate(req));
    }

    /** 反做：冲回结转额，原分摊单置 REVERSED（红冲凭证落在今天） */
    @PostMapping("/{id}/reverse")
    @PreAuthorize("hasAuthority('fin:period')")
    public Result<PriceDiffAllocView> reverse(@PathVariable Long id) {
        return Result.ok(service.reverse(id));
    }

    /** 分摊单列表：传期间看该期，不传看最近 50 条 */
    @GetMapping
    @PreAuthorize("hasAuthority('fin:period')")
    public Result<List<PriceDiffAllocView>> list(@RequestParam(required = false) String period) {
        return Result.ok(service.list(period));
    }
}
