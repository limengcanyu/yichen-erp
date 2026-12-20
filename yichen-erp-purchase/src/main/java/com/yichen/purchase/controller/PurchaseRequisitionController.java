package com.yichen.purchase.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.purchase.dto.PurchaseRequisitionRequest;
import com.yichen.purchase.dto.RequisitionConvertRequest;
import com.yichen.purchase.dto.PurchaseRequisitionResponse;
import com.yichen.purchase.entity.PurchaseOrder;
import com.yichen.purchase.entity.PurchaseRequisition;
import com.yichen.purchase.service.PurchaseRequisitionService;
import lombok.RequiredArgsConstructor;
import java.time.LocalDate;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import com.yichen.workflow.dto.ApprovalActionRequest;
import org.springframework.web.bind.annotation.*;

/**
 * 采购申请（请购单）接口，对标 SAP EBAN。
 * 人工单走这里；MES 推送走开放平台 /api/v1/open/v1/purchase/requisitions。
 */
@RestController
@RequestMapping("/api/v1/purchase/requisitions")
@RequiredArgsConstructor
public class PurchaseRequisitionController {

    private final PurchaseRequisitionService service;

    @GetMapping
    @PreAuthorize("hasAuthority('purchase:requisition')")
    public Result<IPage<PurchaseRequisition>> list(@RequestParam(defaultValue = "1") long pageNum,
                                                   @RequestParam(defaultValue = "20") long pageSize,
                                                   @RequestParam(required = false) String keyword,
                                                   @RequestParam(required = false) String status,
                                                   @RequestParam(required = false) String sourceType,
                                                   @RequestParam(required = false)
                                                   @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
                                                   LocalDate deliveryFrom,
                                                   @RequestParam(required = false)
                                                   @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
                                                   LocalDate deliveryTo,
                                                   @RequestParam(required = false) Boolean noDelivery) {
        return Result.ok(service.page(pageNum, pageSize, keyword, status, sourceType,
                deliveryFrom, deliveryTo, noDelivery));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('purchase:requisition')")
    public Result<PurchaseRequisitionResponse> detail(@PathVariable Long id) {
        return Result.ok(service.detail(id));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('purchase:requisition:edit')")
    public Result<PurchaseRequisition> create(@RequestBody PurchaseRequisitionRequest req) {
        return Result.ok(service.create(req));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('purchase:requisition:edit')")
    public Result<PurchaseRequisitionResponse> update(@PathVariable Long id,
                                                      @RequestBody PurchaseRequisitionRequest req) {
        return Result.ok(service.update(id, req));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('purchase:requisition:delete')")
    public Result<Void> delete(@PathVariable Long id) {
        service.delete(id);
        return Result.ok();
    }

    @PostMapping("/{id}/submit")
    @PreAuthorize("hasAuthority('purchase:requisition:submit')")
    public Result<Void> submit(@PathVariable Long id) {
        service.submit(id);
        return Result.ok();
    }

    @PostMapping("/{id}/approve")
    @PreAuthorize("hasAuthority('purchase:requisition:audit')")
    public Result<Void> approve(@PathVariable Long id) {
        service.approve(id);
        return Result.ok();
    }

    /** 驳回：意见必填（M30 起走审批链） */
    @PostMapping("/{id}/reject")
    @PreAuthorize("hasAuthority('purchase:requisition:audit')")
    public Result<Void> reject(@PathVariable Long id,
                               @RequestBody(required = false) ApprovalActionRequest req) {
        service.reject(id, req == null ? null : req.getComment());
        return Result.ok();
    }

    @PostMapping("/{id}/reopen")
    @PreAuthorize("hasAuthority('purchase:requisition:audit')")
    public Result<Void> reopen(@PathVariable Long id) {
        service.reopen(id);
        return Result.ok();
    }

    /**
     * 转采购订单：请购单不带供应商，这一步指定。
     * body 可选，{@code items} 为空表示各行剩余量全转（兼容老的 {@code ?supplierId=} 调用）。
     */
    @PostMapping("/{id}/convert")
    @PreAuthorize("hasAuthority('purchase:requisition:convert')")
    public Result<PurchaseOrder> convert(@PathVariable Long id,
                                         @RequestParam(required = false) Long supplierId,
                                         @RequestBody(required = false) RequisitionConvertRequest req) {
        Long target = req != null && req.getSupplierId() != null ? req.getSupplierId() : supplierId;
        return Result.ok(service.convert(id, target, req == null ? null : req.getItems()));
    }

    /** 按物料默认供应商自动转单：多供应商会拆成多张采购订单；body 可选（部分转单） */
    @PostMapping("/{id}/convert-auto")
    @PreAuthorize("hasAuthority('purchase:requisition:convert')")
    public Result<java.util.List<PurchaseOrder>> convertAuto(
            @PathVariable Long id,
            @RequestBody(required = false) RequisitionConvertRequest req) {
        return Result.ok(service.convertAuto(id, req == null ? null : req.getItems()));
    }

    @PostMapping("/{id}/close")
    @PreAuthorize("hasAuthority('purchase:requisition:convert')")
    public Result<Void> close(@PathVariable Long id) {
        service.close(id);
        return Result.ok();
    }
}
