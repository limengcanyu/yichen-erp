package com.yichen.purchase.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.purchase.dto.ReceiveRequest;
import com.yichen.purchase.dto.ReceiveResponse;
import com.yichen.purchase.entity.PurchaseReceive;
import com.yichen.purchase.service.PurchaseReceiveService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import com.yichen.workflow.dto.ApprovalActionRequest;
import org.springframework.web.bind.annotation.*;

/**
 * 采购入库单
 */
@RestController
@RequestMapping("/api/v1/purchase/receives")
@RequiredArgsConstructor
public class PurchaseReceiveController {

    private final PurchaseReceiveService receiveService;

    @GetMapping
    @PreAuthorize("hasAuthority('purchase:receive')")
    public Result<IPage<PurchaseReceive>> list(@RequestParam(defaultValue = "1") long pageNum,
                                               @RequestParam(defaultValue = "20") long pageSize,
                                               @RequestParam(required = false) String keyword,
                                               @RequestParam(required = false) String status,
                                               @RequestParam(required = false) String orderNo) {
        return Result.ok(receiveService.page(pageNum, pageSize, keyword, status, orderNo));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('purchase:receive')")
    public Result<ReceiveResponse> detail(@PathVariable Long id) {
        return Result.ok(receiveService.detail(id));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('purchase:receive:edit')")
    public Result<PurchaseReceive> create(@RequestBody ReceiveRequest req) {
        return Result.ok(receiveService.create(req));
    }

    /** 审核：草稿首次点击按规则起流程，待审批时完成我这一步（M30） */
    @PostMapping("/{id}/approve")
    @PreAuthorize("hasAuthority('purchase:receive:audit')")
    public Result<Void> approve(@PathVariable Long id) {
        receiveService.approve(id);
        return Result.ok();
    }

    @PostMapping("/{id}/reject")
    @PreAuthorize("hasAuthority('purchase:receive:audit')")
    public Result<Void> reject(@PathVariable Long id,
                               @RequestBody(required = false) ApprovalActionRequest req) {
        receiveService.reject(id, req == null ? null : req.getComment());
        return Result.ok();
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('purchase:receive:delete')")
    public Result<Void> delete(@PathVariable Long id) {
        receiveService.delete(id);
        return Result.ok();
    }
}
