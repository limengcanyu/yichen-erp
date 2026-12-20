package com.yichen.inventory.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.inventory.dto.TransferRequest;
import com.yichen.inventory.dto.TransferResponse;
import com.yichen.inventory.entity.InvTransfer;
import com.yichen.inventory.service.InvTransferService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import com.yichen.workflow.dto.ApprovalActionRequest;
import org.springframework.web.bind.annotation.*;

/**
 * 库存调拨单
 */
@RestController
@RequestMapping("/api/v1/inventory/transfers")
@RequiredArgsConstructor
public class InvTransferController {

    private final InvTransferService transferService;

    @GetMapping
    @PreAuthorize("hasAuthority('inv:transfer')")
    public Result<IPage<InvTransfer>> list(@RequestParam(defaultValue = "1") long pageNum,
                                           @RequestParam(defaultValue = "20") long pageSize,
                                           @RequestParam(required = false) String keyword,
                                           @RequestParam(required = false) String status) {
        return Result.ok(transferService.page(pageNum, pageSize, keyword, status));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('inv:transfer')")
    public Result<TransferResponse> detail(@PathVariable Long id) {
        return Result.ok(transferService.detail(id));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('inv:transfer:edit')")
    public Result<InvTransfer> create(@RequestBody TransferRequest req) {
        return Result.ok(transferService.create(req));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('inv:transfer:delete')")
    public Result<Void> delete(@PathVariable Long id) {
        transferService.delete(id);
        return Result.ok();
    }

    /** 审核：草稿首次点击按规则起流程，待审批时完成我这一步（M30） */
    @PostMapping("/{id}/approve")
    @PreAuthorize("hasAuthority('inv:transfer:audit')")
    public Result<Void> approve(@PathVariable Long id) {
        transferService.approve(id);
        return Result.ok();
    }

    @PostMapping("/{id}/reject")
    @PreAuthorize("hasAuthority('inv:transfer:audit')")
    public Result<Void> reject(@PathVariable Long id,
                               @RequestBody(required = false) ApprovalActionRequest req) {
        transferService.reject(id, req == null ? null : req.getComment());
        return Result.ok();
    }
}
