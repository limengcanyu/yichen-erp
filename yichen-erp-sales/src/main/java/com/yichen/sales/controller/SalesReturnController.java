package com.yichen.sales.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.sales.dto.SalesReturnCreateRequest;
import com.yichen.sales.dto.SalesReturnResponse;
import com.yichen.sales.dto.SalesReturnableLineView;
import com.yichen.sales.entity.SalesReturn;
import com.yichen.sales.service.SalesReturnService;
import com.yichen.workflow.dto.ApprovalActionRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 销售退货单（M44）
 */
@RestController
@RequestMapping("/api/v1/sales/returns")
@RequiredArgsConstructor
public class SalesReturnController {

    private final SalesReturnService returnService;

    @GetMapping
    @PreAuthorize("hasAuthority('sales:return')")
    public Result<IPage<SalesReturn>> list(@RequestParam(defaultValue = "1") long pageNum,
                                           @RequestParam(defaultValue = "20") long pageSize,
                                           @RequestParam(required = false) String keyword,
                                           @RequestParam(required = false) String status,
                                           @RequestParam(required = false) Long customerId) {
        return Result.ok(returnService.page(pageNum, pageSize, keyword, status, customerId));
    }

    /** 可退出库行（新建退货单挑行用）：只回「出库单已审核 + 可退 > 0」的行 */
    @GetMapping("/returnable-lines")
    @PreAuthorize("hasAuthority('sales:return')")
    public Result<List<SalesReturnableLineView>> returnableLines(@RequestParam Long deliveryId,
                                                                 @RequestParam(required = false) String keyword) {
        return Result.ok(returnService.returnableLines(deliveryId, keyword));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('sales:return')")
    public Result<SalesReturnResponse> detail(@PathVariable Long id) {
        return Result.ok(returnService.detail(id));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('sales:return:edit')")
    public Result<SalesReturn> create(@RequestBody SalesReturnCreateRequest req) {
        return Result.ok(returnService.create(req));
    }

    /** 审核：草稿首次点击按规则起流程，待审批时完成我这一步（M30） */
    @PostMapping("/{id}/approve")
    @PreAuthorize("hasAuthority('sales:return:audit')")
    public Result<Void> approve(@PathVariable Long id) {
        returnService.approve(id);
        return Result.ok();
    }

    @PostMapping("/{id}/reject")
    @PreAuthorize("hasAuthority('sales:return:audit')")
    public Result<Void> reject(@PathVariable Long id,
                               @RequestBody(required = false) ApprovalActionRequest req) {
        returnService.reject(id, req == null ? null : req.getComment());
        return Result.ok();
    }

    /** 作废：已审核的退货单不再执行，不回滚已发生的库存/应收/凭证（坑 18） */
    @PostMapping("/{id}/close")
    @PreAuthorize("hasAuthority('sales:return:audit')")
    public Result<Void> close(@PathVariable Long id) {
        returnService.close(id);
        return Result.ok();
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('sales:return:delete')")
    public Result<Void> delete(@PathVariable Long id) {
        returnService.deleteReturn(id);
        return Result.ok();
    }
}
