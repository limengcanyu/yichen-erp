package com.yichen.inventory.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.inventory.dto.CheckRequest;
import com.yichen.inventory.dto.CheckResponse;
import com.yichen.inventory.entity.InvCheck;
import com.yichen.inventory.service.InvCheckService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

/**
 * 库存盘点单
 */
@RestController
@RequestMapping("/api/v1/inventory/checks")
@RequiredArgsConstructor
public class InvCheckController {

    private final InvCheckService checkService;

    @GetMapping
    @PreAuthorize("hasAuthority('inv:check')")
    public Result<IPage<InvCheck>> list(@RequestParam(defaultValue = "1") long pageNum,
                                        @RequestParam(defaultValue = "20") long pageSize,
                                        @RequestParam(required = false) String keyword,
                                        @RequestParam(required = false) String status) {
        return Result.ok(checkService.page(pageNum, pageSize, keyword, status));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('inv:check')")
    public Result<CheckResponse> detail(@PathVariable Long id) {
        return Result.ok(checkService.detail(id));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('inv:check:edit')")
    public Result<InvCheck> create(@RequestBody CheckRequest req) {
        return Result.ok(checkService.create(req));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('inv:check:delete')")
    public Result<Void> delete(@PathVariable Long id) {
        checkService.delete(id);
        return Result.ok();
    }

    @PostMapping("/{id}/approve")
    @PreAuthorize("hasAuthority('inv:check:audit')")
    public Result<Void> approve(@PathVariable Long id) {
        checkService.approve(id);
        return Result.ok();
    }
}
