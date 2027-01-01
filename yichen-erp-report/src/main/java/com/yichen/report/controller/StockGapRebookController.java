package com.yichen.report.controller;

import com.yichen.common.Result;
import com.yichen.report.dto.StockGapRebookRequest;
import com.yichen.report.dto.StockGapRebookResult;
import com.yichen.report.service.StockGapRebookService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 存货缺口单据重记账（M131）。
 *
 * <p>放在 {@code /finance} 下而不是 {@code /reports} 下：它<b>写账</b>，读口是
 * {@code GET /reports/inventory/voucher-gap}。权限沿用 {@code fin:period}——
 * 与「期末关账」同一批人同一份责任，也避开了新增权限码要动的三处渲染（坑 49）。</p>
 */
@RestController
@RequestMapping("/api/v1/finance/stock-gap")
@RequiredArgsConstructor
public class StockGapRebookController {

    private final StockGapRebookService rebookService;

    /** 重记账：{@code MISSING} 按族模板、{@code VOIDED} 照抄原凭证；复跑幂等 */
    @PostMapping("/rebook")
    @PreAuthorize("hasAuthority('fin:period')")
    public Result<StockGapRebookResult> rebook(@RequestBody(required = false) StockGapRebookRequest request) {
        return Result.ok(rebookService.rebook(request == null ? new StockGapRebookRequest() : request));
    }
}
