package com.yichen.purchase.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.purchase.dto.PurchaseOrderRequest;
import com.yichen.purchase.dto.PurchaseOrderResponse;
import com.yichen.purchase.entity.PurchaseOrder;
import com.yichen.purchase.service.PurchaseOrderService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import com.yichen.workflow.dto.ApprovalActionRequest;
import org.springframework.web.bind.annotation.*;

/**
 * 采购订单（接口级权限校验）
 */
@RestController
@RequestMapping("/api/v1/purchase/orders")
@RequiredArgsConstructor
public class PurchaseOrderController {

    private final PurchaseOrderService orderService;

    @GetMapping
    @PreAuthorize("hasAuthority('purchase:order')")
    public Result<IPage<PurchaseOrder>> list(@RequestParam(defaultValue = "1") long pageNum,
                                             @RequestParam(defaultValue = "20") long pageSize,
                                             @RequestParam(required = false) String keyword,
                                             @RequestParam(required = false) String status,
                                             @RequestParam(required = false) String deliveryStatus,
                                             @RequestParam(defaultValue = "7") int dueSoonDays,
                                             @RequestParam(required = false) String sourcePrNo,
                                             @RequestParam(required = false) String invoiceStatus) {
        return Result.ok(orderService.page(pageNum, pageSize, keyword, status, deliveryStatus, dueSoonDays,
                sourcePrNo, invoiceStatus));
    }

    /** 到货提醒：逾期未到 + N 日内到期（行级），工作台卡片与催货清单共用 */
    @GetMapping("/delivery-alerts")
    @PreAuthorize("hasAuthority('purchase:order')")
    public Result<java.util.List<com.yichen.purchase.dto.DeliveryAlertView>> deliveryAlerts(
            @RequestParam(defaultValue = "7") int days) {
        return Result.ok(orderService.deliveryAlerts(days));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('purchase:order')")
    public Result<PurchaseOrderResponse> detail(@PathVariable Long id) {
        return Result.ok(orderService.detail(id));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('purchase:order:edit')")
    public Result<PurchaseOrder> create(@RequestBody PurchaseOrderRequest req) {
        return Result.ok(orderService.create(req));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('purchase:order:edit')")
    public Result<PurchaseOrderResponse> update(@PathVariable Long id, @RequestBody PurchaseOrderRequest req) {
        return Result.ok(orderService.update(id, req));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('purchase:order:delete')")
    public Result<Void> delete(@PathVariable Long id) {
        orderService.delete(id);
        return Result.ok();
    }

    @PostMapping("/{id}/submit")
    @PreAuthorize("hasAuthority('purchase:order:submit')")
    public Result<Void> submit(@PathVariable Long id) {
        orderService.submit(id);
        return Result.ok();
    }

    @PostMapping("/{id}/approve")
    @PreAuthorize("hasAuthority('purchase:order:audit')")
    public Result<Void> approve(@PathVariable Long id) {
        orderService.approve(id);
        return Result.ok();
    }

    /** 驳回：意见必填（M30 起走审批链，意见落在审批历史里） */
    @PostMapping("/{id}/reject")
    @PreAuthorize("hasAuthority('purchase:order:audit')")
    public Result<Void> reject(@PathVariable Long id,
                               @RequestBody(required = false) ApprovalActionRequest req) {
        orderService.reject(id, req == null ? null : req.getComment());
        return Result.ok();
    }

    /** 驳回回草稿：重新编辑或删除的前置操作 */
    @PostMapping("/{id}/reopen")
    @PreAuthorize("hasAuthority('purchase:order:submit')")
    public Result<Void> reopen(@PathVariable Long id) {
        orderService.reopenToDraft(id);
        return Result.ok();
    }

    @PostMapping("/{id}/close")
    @PreAuthorize("hasAuthority('purchase:order:close')")
    public Result<Void> close(@PathVariable Long id) {
        orderService.close(id);
        return Result.ok();
    }
}
