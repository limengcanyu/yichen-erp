package com.yichen.inventory.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.inventory.dto.SerialDisposalCandidate;
import com.yichen.inventory.dto.SerialDisposalRequest;
import com.yichen.inventory.dto.SerialDisposalResponse;
import com.yichen.inventory.entity.InvSerialDisposal;
import com.yichen.inventory.service.SerialDisposalService;
import com.yichen.workflow.dto.ApprovalActionRequest;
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

import java.util.List;

/**
 * 序列号处置单（M70）：报废 / 让步接收。
 */
@RestController
@RequestMapping("/api/v1/inventory/serial-disposals")
@RequiredArgsConstructor
public class SerialDisposalController {

    private final SerialDisposalService disposalService;

    @GetMapping
    @PreAuthorize("hasAuthority('inv:disposal')")
    public Result<IPage<InvSerialDisposal>> list(@RequestParam(defaultValue = "1") long pageNum,
                                                 @RequestParam(defaultValue = "20") long pageSize,
                                                 @RequestParam(required = false) String keyword,
                                                 @RequestParam(required = false) String status,
                                                 @RequestParam(required = false) String disposalType) {
        return Result.ok(disposalService.page(pageNum, pageSize, keyword, status, disposalType));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('inv:disposal')")
    public Result<SerialDisposalResponse> detail(@PathVariable Long id) {
        return Result.ok(disposalService.detail(id));
    }

    /** 可处置的不合格件：检验结论 FAILED、在库、未被在途处置单占用 */
    @GetMapping("/failed-serials")
    @PreAuthorize("hasAuthority('inv:disposal')")
    public Result<List<SerialDisposalCandidate>> failedSerials(
            @RequestParam(required = false) Long materialId,
            @RequestParam(required = false) Long warehouseId,
            @RequestParam(required = false) String keyword) {
        return Result.ok(disposalService.failedSerials(materialId, warehouseId, keyword));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('inv:disposal:edit')")
    public Result<InvSerialDisposal> create(@RequestBody SerialDisposalRequest req) {
        return Result.ok(disposalService.create(req));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('inv:disposal:edit')")
    public Result<InvSerialDisposal> update(@PathVariable Long id, @RequestBody SerialDisposalRequest req) {
        return Result.ok(disposalService.update(id, req));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('inv:disposal:edit')")
    public Result<Void> delete(@PathVariable Long id) {
        disposalService.delete(id);
        return Result.ok();
    }

    /** 审核：草稿首次点击按规则起流程，待审批时完成我这一步（M30） */
    @PostMapping("/{id}/approve")
    @PreAuthorize("hasAuthority('inv:disposal:audit')")
    public Result<Void> approve(@PathVariable Long id) {
        disposalService.approve(id);
        return Result.ok();
    }

    @PostMapping("/{id}/reject")
    @PreAuthorize("hasAuthority('inv:disposal:audit')")
    public Result<Void> reject(@PathVariable Long id,
                               @RequestBody(required = false) ApprovalActionRequest req) {
        disposalService.reject(id, req == null ? null : req.getComment());
        return Result.ok();
    }
}
