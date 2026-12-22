package com.yichen.sales.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.sales.dto.QuotationConvertRequest;
import com.yichen.sales.dto.QuotationConvertResponse;
import com.yichen.sales.dto.QuotationRequest;
import com.yichen.sales.dto.QuotationResponse;
import com.yichen.sales.entity.SalesQuotation;
import com.yichen.sales.service.SalesQuotationService;
import com.yichen.workflow.dto.ApprovalActionRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

/**
 * 销售报价单（M48，接口级权限校验）。
 *
 * <p>报价不是合同：这些接口不产生任何库存/财务/信用副作用，唯一的写外溢是
 * {@code /convert} 生成的**草稿**销售订单。</p>
 */
@RestController
@RequestMapping("/api/v1/sales/quotations")
@RequiredArgsConstructor
public class SalesQuotationController {

    private final SalesQuotationService quotationService;

    @GetMapping
    @PreAuthorize("hasAuthority('sales:quotation')")
    public Result<IPage<SalesQuotation>> list(@RequestParam(defaultValue = "1") long pageNum,
                                              @RequestParam(defaultValue = "20") long pageSize,
                                              @RequestParam(required = false) String keyword,
                                              @RequestParam(required = false) String status,
                                              @RequestParam(required = false) Boolean onlyOpen,
                                              @RequestParam(required = false) Boolean onlyExpired,
                                              @RequestParam(required = false) Long customerId) {
        return Result.ok(quotationService.page(pageNum, pageSize, keyword, status,
                onlyOpen, onlyExpired, customerId));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('sales:quotation')")
    public Result<QuotationResponse> detail(@PathVariable Long id) {
        return Result.ok(quotationService.detail(id));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('sales:quotation:edit')")
    public Result<SalesQuotation> create(@RequestBody QuotationRequest req) {
        return Result.ok(quotationService.create(req));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('sales:quotation:edit')")
    public Result<QuotationResponse> update(@PathVariable Long id, @RequestBody QuotationRequest req) {
        return Result.ok(quotationService.update(id, req));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('sales:quotation:delete')")
    public Result<Void> delete(@PathVariable Long id) {
        quotationService.delete(id);
        return Result.ok();
    }

    @PostMapping("/{id}/submit")
    @PreAuthorize("hasAuthority('sales:quotation:submit')")
    public Result<Void> submit(@PathVariable Long id) {
        quotationService.submit(id);
        return Result.ok();
    }

    @PostMapping("/{id}/approve")
    @PreAuthorize("hasAuthority('sales:quotation:audit')")
    public Result<Void> approve(@PathVariable Long id) {
        quotationService.approve(id);
        return Result.ok();
    }

    @PostMapping("/{id}/reject")
    @PreAuthorize("hasAuthority('sales:quotation:audit')")
    public Result<Void> reject(@PathVariable Long id,
                               @RequestBody(required = false) ApprovalActionRequest req) {
        quotationService.reject(id, req == null ? null : req.getComment());
        return Result.ok();
    }

    /** 驳回回草稿：重新改价或删除的前置操作 */
    @PostMapping("/{id}/reopen")
    @PreAuthorize("hasAuthority('sales:quotation:submit')")
    public Result<Void> reopen(@PathVariable Long id) {
        quotationService.reopen(id);
        return Result.ok();
    }

    @PostMapping("/{id}/close")
    @PreAuthorize("hasAuthority('sales:quotation:close')")
    public Result<Void> close(@PathVariable Long id) {
        quotationService.close(id);
        return Result.ok();
    }

    /** 转销售订单：生成草稿，订单自己走提交/审批 */
    @PostMapping("/{id}/convert")
    @PreAuthorize("hasAuthority('sales:quotation:convert')")
    public Result<QuotationConvertResponse> convert(@PathVariable Long id,
                                                    @RequestBody(required = false) QuotationConvertRequest req) {
        return Result.ok(quotationService.convert(id, req));
    }
}
