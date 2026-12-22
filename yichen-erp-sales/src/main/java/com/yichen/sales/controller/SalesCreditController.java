package com.yichen.sales.controller;

import com.yichen.common.Result;
import com.yichen.sales.dto.CreditCheckResult;
import com.yichen.sales.dto.CreditViewPage;
import com.yichen.sales.dto.CreditViewRow;
import com.yichen.sales.service.SalesCreditService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;

/**
 * 客户信用（M47）：视图 / 明细 / 预检，全部只读。
 * <p>改额度在 {@code PUT /api/v1/base/customers/{id}/credit}（唯一写入口）。</p>
 */
@RestController
@RequestMapping("/api/v1/sales/credit")
@RequiredArgsConstructor
public class SalesCreditController {

    private final SalesCreditService creditService;

    @GetMapping
    @PreAuthorize("hasAuthority('sales:credit')")
    public Result<CreditViewPage> view(@RequestParam(defaultValue = "1") long pageNum,
                                       @RequestParam(defaultValue = "20") long pageSize,
                                       @RequestParam(required = false) String keyword,
                                       @RequestParam(defaultValue = "false") boolean onlyOver,
                                       @RequestParam(defaultValue = "false") boolean onlyOverdue) {
        return Result.ok(creditService.view(pageNum, pageSize, keyword, onlyOver, onlyOverdue));
    }

    /**
     * 预检：前端选客户 / 改数量时调它画额度条。
     * {@code excludeOrderId} 由订单编辑页传（本单自身不算占用，设计 §5②）。
     */
    @GetMapping("/check")
    @PreAuthorize("hasAnyAuthority('sales:credit','sales:order','sales:delivery','sales:quotation')")
    public Result<CreditCheckResult> check(@RequestParam Long customerId,
                                           @RequestParam(required = false) BigDecimal amount,
                                           @RequestParam(required = false) Long excludeOrderId) {
        return Result.ok(creditService.check(customerId, amount, excludeOrderId));
    }

    @GetMapping("/{customerId}")
    @PreAuthorize("hasAuthority('sales:credit')")
    public Result<CreditViewRow.Detail> detail(@PathVariable Long customerId) {
        return Result.ok(creditService.detail(customerId));
    }
}
