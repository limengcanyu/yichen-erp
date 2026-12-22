package com.yichen.purchase.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.purchase.dto.PurchaseQuotationRequest;
import com.yichen.purchase.dto.PurchaseQuotationResponse;
import com.yichen.purchase.dto.QuotationCompareRow;
import com.yichen.purchase.dto.QuotationConvertRequest;
import com.yichen.purchase.dto.QuotationConvertResponse;
import com.yichen.purchase.entity.PurchaseQuotation;
import com.yichen.purchase.service.PurchaseQuotationService;
import com.yichen.workflow.dto.ApprovalActionRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 采购报价单（M49，接口级权限校验）。
 *
 * <p>报价不是承诺：这些接口不产生任何库存/财务/在途副作用，唯一的写外溢是
 * {@code /convert} 生成的**草稿**采购订单。</p>
 */
@RestController
@RequestMapping("/api/v1/purchase/quotations")
@RequiredArgsConstructor
public class PurchaseQuotationController {

    private final PurchaseQuotationService quotationService;

    /**
     * 比价：同一物料横向拉多个供应商的报价。
     *
     * <p><b>必须声明在 {@code /{id}} 之前</b>：否则 {@code compare} 会被当成 id
     * 去转 Long，报 400 而不是命中本方法。</p>
     */
    @GetMapping("/compare")
    @PreAuthorize("hasAuthority('purchase:quotation')")
    public Result<List<QuotationCompareRow>> compare(@RequestParam Long materialId,
                                                     @RequestParam(required = false) Boolean validOnly,
                                                     @RequestParam(required = false) Integer limit) {
        return Result.ok(quotationService.compare(materialId, validOnly, limit));
    }

    @GetMapping
    @PreAuthorize("hasAuthority('purchase:quotation')")
    public Result<IPage<PurchaseQuotation>> list(@RequestParam(defaultValue = "1") long pageNum,
                                                 @RequestParam(defaultValue = "20") long pageSize,
                                                 @RequestParam(required = false) String keyword,
                                                 @RequestParam(required = false) String status,
                                                 @RequestParam(required = false) Boolean onlyOpen,
                                                 @RequestParam(required = false) Boolean onlyExpired,
                                                 @RequestParam(required = false) Long supplierId) {
        return Result.ok(quotationService.page(pageNum, pageSize, keyword, status,
                onlyOpen, onlyExpired, supplierId));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('purchase:quotation')")
    public Result<PurchaseQuotationResponse> detail(@PathVariable Long id) {
        return Result.ok(quotationService.detail(id));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('purchase:quotation:edit')")
    public Result<PurchaseQuotation> create(@RequestBody PurchaseQuotationRequest req) {
        return Result.ok(quotationService.create(req));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('purchase:quotation:edit')")
    public Result<PurchaseQuotationResponse> update(@PathVariable Long id,
                                                    @RequestBody PurchaseQuotationRequest req) {
        return Result.ok(quotationService.update(id, req));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('purchase:quotation:delete')")
    public Result<Void> delete(@PathVariable Long id) {
        quotationService.delete(id);
        return Result.ok();
    }

    @PostMapping("/{id}/submit")
    @PreAuthorize("hasAuthority('purchase:quotation:submit')")
    public Result<Void> submit(@PathVariable Long id) {
        quotationService.submit(id);
        return Result.ok();
    }

    @PostMapping("/{id}/approve")
    @PreAuthorize("hasAuthority('purchase:quotation:audit')")
    public Result<Void> approve(@PathVariable Long id) {
        quotationService.approve(id);
        return Result.ok();
    }

    @PostMapping("/{id}/reject")
    @PreAuthorize("hasAuthority('purchase:quotation:audit')")
    public Result<Void> reject(@PathVariable Long id,
                               @RequestBody(required = false) ApprovalActionRequest req) {
        quotationService.reject(id, req == null ? null : req.getComment());
        return Result.ok();
    }

    /** 驳回回草稿：重新改价或删除的前置操作 */
    @PostMapping("/{id}/reopen")
    @PreAuthorize("hasAuthority('purchase:quotation:submit')")
    public Result<Void> reopen(@PathVariable Long id) {
        quotationService.reopen(id);
        return Result.ok();
    }

    @PostMapping("/{id}/close")
    @PreAuthorize("hasAuthority('purchase:quotation:close')")
    public Result<Void> close(@PathVariable Long id) {
        quotationService.close(id);
        return Result.ok();
    }

    /** 转采购订单：生成草稿，订单自己走提交/审批 */
    @PostMapping("/{id}/convert")
    @PreAuthorize("hasAuthority('purchase:quotation:convert')")
    public Result<QuotationConvertResponse> convert(@PathVariable Long id,
                                                    @RequestBody(required = false) QuotationConvertRequest req) {
        return Result.ok(quotationService.convert(id, req));
    }
}
