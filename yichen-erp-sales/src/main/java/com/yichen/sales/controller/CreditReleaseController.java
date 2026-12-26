package com.yichen.sales.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.sales.dto.CreditReleaseSaveRequest;
import com.yichen.sales.entity.SalesCreditRelease;
import com.yichen.sales.service.CreditReleaseService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 客户信用放行（M103）：一客户 + 一张销售订单，审批通过且未过期时豁免「额度超限」。
 *
 * <p>审批动作（approve/reject）走 M30 引擎鉴权，权限码在 {@code ApprovalSupport}
 * 映射成 {@code sales:credit-release:audit}，Controller 上不再重复声明。</p>
 */
@RestController
@RequestMapping("/api/v1/sales/credit-releases")
@RequiredArgsConstructor
public class CreditReleaseController {

    private final CreditReleaseService releaseService;

    @GetMapping
    @PreAuthorize("hasAuthority('sales:credit-release')")
    public Result<IPage<SalesCreditRelease>> page(@RequestParam(defaultValue = "1") long pageNum,
                                                  @RequestParam(defaultValue = "20") long pageSize,
                                                  @RequestParam(required = false) String status,
                                                  @RequestParam(required = false) String keyword) {
        return Result.ok(releaseService.page(pageNum, pageSize, status, keyword));
    }

    /** 订单页信用条用：跟着业务页走，不要求 `sales:credit-release`（M47 预检 403 的教训） */
    @GetMapping("/active")
    @PreAuthorize("hasAnyAuthority('sales:credit-release','sales:order','sales:delivery')")
    public Result<Map<String, Object>> active(@RequestParam(required = false) Long orderId) {
        return Result.ok(releaseService.activeOfOrder(orderId));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('sales:credit-release')")
    public Result<SalesCreditRelease> detail(@PathVariable Long id) {
        return Result.ok(releaseService.detail(id));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('sales:credit-release:manage')")
    public Result<SalesCreditRelease> create(@RequestBody CreditReleaseSaveRequest req) {
        return Result.ok(releaseService.create(req));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('sales:credit-release:manage')")
    public Result<SalesCreditRelease> update(@PathVariable Long id,
                                             @RequestBody CreditReleaseSaveRequest req) {
        return Result.ok(releaseService.update(id, req));
    }

    @PostMapping("/{id}/submit")
    @PreAuthorize("hasAuthority('sales:credit-release:manage')")
    public Result<Void> submit(@PathVariable Long id) {
        releaseService.submit(id);
        return Result.ok(null);
    }

    @PostMapping("/{id}/approve")
    public Result<Void> approve(@PathVariable Long id) {
        releaseService.approve(id);
        return Result.ok(null);
    }

    @PostMapping("/{id}/reject")
    public Result<Void> reject(@PathVariable Long id,
                               @RequestParam(required = false) String comment) {
        releaseService.reject(id, comment);
        return Result.ok(null);
    }

    @PostMapping("/{id}/close")
    @PreAuthorize("hasAuthority('sales:credit-release:manage')")
    public Result<Void> close(@PathVariable Long id, @RequestParam String reason) {
        releaseService.close(id, reason);
        return Result.ok(null);
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('sales:credit-release:manage')")
    public Result<Void> delete(@PathVariable Long id) {
        releaseService.delete(id);
        return Result.ok(null);
    }
}
