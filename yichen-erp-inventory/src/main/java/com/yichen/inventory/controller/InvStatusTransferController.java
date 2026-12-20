package com.yichen.inventory.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.inventory.dto.StatusTransferRequest;
import com.yichen.inventory.dto.StatusTransferResponse;
import com.yichen.inventory.entity.InvStatusTransfer;
import com.yichen.inventory.service.InvStatusTransferService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import com.yichen.workflow.dto.ApprovalActionRequest;
import org.springframework.web.bind.annotation.*;

/**
 * 库存状态转移单（非限制 / 质检 / 冻结之间搬数量）
 */
@RestController
@RequestMapping("/api/v1/inventory/stock-transfers")
@RequiredArgsConstructor
public class InvStatusTransferController {

    private final InvStatusTransferService transferService;

    @GetMapping
    @PreAuthorize("hasAuthority('inv:status')")
    public Result<IPage<InvStatusTransfer>> list(@RequestParam(defaultValue = "1") long pageNum,
                                                @RequestParam(defaultValue = "20") long pageSize,
                                                @RequestParam(required = false) String keyword,
                                                @RequestParam(required = false) String status,
                                                @RequestParam(required = false) String fromStatus,
                                                @RequestParam(required = false) String toStatus) {
        return Result.ok(transferService.page(pageNum, pageSize, keyword, status, fromStatus, toStatus));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('inv:status')")
    public Result<StatusTransferResponse> detail(@PathVariable Long id) {
        return Result.ok(transferService.detail(id));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('inv:status:edit')")
    public Result<InvStatusTransfer> create(@RequestBody StatusTransferRequest req) {
        return Result.ok(transferService.create(req));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('inv:status:delete')")
    public Result<Void> delete(@PathVariable Long id) {
        transferService.delete(id);
        return Result.ok();
    }

    /** 审核：草稿首次点击按规则起流程，待审批时完成我这一步（M30） */
    @PostMapping("/{id}/approve")
    @PreAuthorize("hasAuthority('inv:status:audit')")
    public Result<Void> approve(@PathVariable Long id) {
        transferService.approve(id);
        return Result.ok();
    }

    @PostMapping("/{id}/reject")
    @PreAuthorize("hasAuthority('inv:status:audit')")
    public Result<Void> reject(@PathVariable Long id,
                               @RequestBody(required = false) ApprovalActionRequest req) {
        transferService.reject(id, req == null ? null : req.getComment());
        return Result.ok();
    }
}
