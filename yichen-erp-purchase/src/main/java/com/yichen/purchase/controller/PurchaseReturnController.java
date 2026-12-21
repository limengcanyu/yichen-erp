package com.yichen.purchase.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.purchase.dto.ReturnCreateRequest;
import com.yichen.purchase.dto.ReturnResponse;
import com.yichen.purchase.dto.ReturnableLineView;
import com.yichen.purchase.entity.PurchaseReturn;
import com.yichen.purchase.service.PurchaseReturnService;
import com.yichen.workflow.dto.ApprovalActionRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 采购退货单（M43）
 */
@RestController
@RequestMapping("/api/v1/purchase/returns")
@RequiredArgsConstructor
public class PurchaseReturnController {

    private final PurchaseReturnService returnService;

    @GetMapping
    @PreAuthorize("hasAuthority('purchase:return')")
    public Result<IPage<PurchaseReturn>> list(@RequestParam(defaultValue = "1") long pageNum,
                                              @RequestParam(defaultValue = "20") long pageSize,
                                              @RequestParam(required = false) String keyword,
                                              @RequestParam(required = false) String status,
                                              @RequestParam(required = false) Long supplierId) {
        return Result.ok(returnService.page(pageNum, pageSize, keyword, status, supplierId));
    }

    /** 可退入库行（新建退货单挑行用）：只回「已审核 + 可退 > 0」的行 */
    @GetMapping("/returnable-lines")
    @PreAuthorize("hasAuthority('purchase:return')")
    public Result<List<ReturnableLineView>> returnableLines(@RequestParam Long supplierId,
                                                            @RequestParam(required = false) String keyword) {
        return Result.ok(returnService.returnableLines(supplierId, keyword));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('purchase:return')")
    public Result<ReturnResponse> detail(@PathVariable Long id) {
        return Result.ok(returnService.detail(id));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('purchase:return:edit')")
    public Result<PurchaseReturn> create(@RequestBody ReturnCreateRequest req) {
        return Result.ok(returnService.create(req));
    }

    /** 审核：草稿首次点击按规则起流程，待审批时完成我这一步（M30） */
    @PostMapping("/{id}/approve")
    @PreAuthorize("hasAuthority('purchase:return:audit')")
    public Result<Void> approve(@PathVariable Long id) {
        returnService.approve(id);
        return Result.ok();
    }

    @PostMapping("/{id}/reject")
    @PreAuthorize("hasAuthority('purchase:return:audit')")
    public Result<Void> reject(@PathVariable Long id,
                               @RequestBody(required = false) ApprovalActionRequest req) {
        returnService.reject(id, req == null ? null : req.getComment());
        return Result.ok();
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('purchase:return:delete')")
    public Result<Void> delete(@PathVariable Long id) {
        returnService.deleteReturn(id);
        return Result.ok();
    }
}
