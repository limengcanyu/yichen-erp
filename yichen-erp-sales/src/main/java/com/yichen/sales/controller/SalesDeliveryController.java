package com.yichen.sales.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.sales.dto.DeliveryRequest;
import com.yichen.sales.dto.DeliveryResponse;
import com.yichen.sales.entity.SalesDelivery;
import com.yichen.sales.service.SalesDeliveryService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import com.yichen.workflow.dto.ApprovalActionRequest;
import org.springframework.web.bind.annotation.*;

/**
 * 销售出库单
 */
@RestController
@RequestMapping("/api/v1/sales/deliveries")
@RequiredArgsConstructor
public class SalesDeliveryController {

    private final SalesDeliveryService deliveryService;

    @GetMapping
    @PreAuthorize("hasAuthority('sales:delivery')")
    public Result<IPage<SalesDelivery>> list(@RequestParam(defaultValue = "1") long pageNum,
                                             @RequestParam(defaultValue = "20") long pageSize,
                                             @RequestParam(required = false) String keyword,
                                             @RequestParam(required = false) String status,
                                             @RequestParam(required = false) String orderNo) {
        return Result.ok(deliveryService.page(pageNum, pageSize, keyword, status, orderNo));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('sales:delivery')")
    public Result<DeliveryResponse> detail(@PathVariable Long id) {
        return Result.ok(deliveryService.detail(id));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('sales:delivery:edit')")
    public Result<SalesDelivery> create(@RequestBody DeliveryRequest req) {
        return Result.ok(deliveryService.create(req));
    }

    /** 审核：草稿首次点击按规则起流程，待审批时完成我这一步（M30） */
    @PostMapping("/{id}/approve")
    @PreAuthorize("hasAuthority('sales:delivery:audit')")
    public Result<Void> approve(@PathVariable Long id) {
        deliveryService.approve(id);
        return Result.ok();
    }

    @PostMapping("/{id}/reject")
    @PreAuthorize("hasAuthority('sales:delivery:audit')")
    public Result<Void> reject(@PathVariable Long id,
                               @RequestBody(required = false) ApprovalActionRequest req) {
        deliveryService.reject(id, req == null ? null : req.getComment());
        return Result.ok();
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('sales:delivery:delete')")
    public Result<Void> delete(@PathVariable Long id) {
        deliveryService.delete(id);
        return Result.ok();
    }
}
