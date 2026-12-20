package com.yichen.sales.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.sales.dto.SalesOrderRequest;
import com.yichen.sales.dto.SalesOrderResponse;
import com.yichen.sales.entity.SalesOrder;
import com.yichen.sales.service.SalesOrderService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import com.yichen.workflow.dto.ApprovalActionRequest;
import org.springframework.web.bind.annotation.*;

/**
 * 销售订单（接口级权限校验）
 */
@RestController
@RequestMapping("/api/v1/sales/orders")
@RequiredArgsConstructor
public class SalesOrderController {

    private final SalesOrderService orderService;

    @GetMapping
    @PreAuthorize("hasAuthority('sales:order')")
    public Result<IPage<SalesOrder>> list(@RequestParam(defaultValue = "1") long pageNum,
                                          @RequestParam(defaultValue = "20") long pageSize,
                                          @RequestParam(required = false) String keyword,
                                          @RequestParam(required = false) String status,
                                          @RequestParam(required = false) String promiseStatus) {
        return Result.ok(orderService.page(pageNum, pageSize, keyword, status, promiseStatus));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('sales:order')")
    public Result<SalesOrderResponse> detail(@PathVariable Long id) {
        return Result.ok(orderService.detail(id));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('sales:order:edit')")
    public Result<SalesOrder> create(@RequestBody SalesOrderRequest req) {
        return Result.ok(orderService.create(req));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('sales:order:edit')")
    public Result<SalesOrderResponse> update(@PathVariable Long id, @RequestBody SalesOrderRequest req) {
        return Result.ok(orderService.update(id, req));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('sales:order:delete')")
    public Result<Void> delete(@PathVariable Long id) {
        orderService.delete(id);
        return Result.ok();
    }

    @PostMapping("/{id}/submit")
    @PreAuthorize("hasAuthority('sales:order:submit')")
    public Result<Void> submit(@PathVariable Long id) {
        orderService.submit(id);
        return Result.ok();
    }

    @PostMapping("/{id}/approve")
    @PreAuthorize("hasAuthority('sales:order:audit')")
    public Result<Void> approve(@PathVariable Long id) {
        orderService.approve(id);
        return Result.ok();
    }

    /** 驳回：意见必填（M30 起走审批链） */
    @PostMapping("/{id}/reject")
    @PreAuthorize("hasAuthority('sales:order:audit')")
    public Result<Void> reject(@PathVariable Long id,
                               @RequestBody(required = false) ApprovalActionRequest req) {
        orderService.reject(id, req == null ? null : req.getComment());
        return Result.ok();
    }

    /** 驳回回草稿：重新编辑或删除的前置操作 */
    @PostMapping("/{id}/reopen")
    @PreAuthorize("hasAuthority('sales:order:submit')")
    public Result<Void> reopen(@PathVariable Long id) {
        orderService.reopenToDraft(id);
        return Result.ok();
    }

    @PostMapping("/{id}/close")
    @PreAuthorize("hasAuthority('sales:order:close')")
    public Result<Void> close(@PathVariable Long id) {
        orderService.close(id);
        return Result.ok();
    }
}
