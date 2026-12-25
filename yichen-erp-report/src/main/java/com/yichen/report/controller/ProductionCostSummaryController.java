package com.yichen.report.controller;

import com.yichen.common.Result;
import com.yichen.report.dto.ProductionCostSummaryView;
import com.yichen.report.service.ProductionCostSummaryService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 生产成本月结与在制品对账（M76）。
 *
 * <p>挂在既有 {@code /api/v1/reports/production} 下（与工单成本同一个前缀），
 * 权限沿用 {@code report:analysis}，零新权限码（坑 49：新增页面不用改角色授权）。
 */
@RestController
@RequestMapping("/api/v1/reports/production")
@RequiredArgsConstructor
public class ProductionCostSummaryController {

    private final ProductionCostSummaryService service;

    /**
     * @param period 期间 yyyy-MM，空表示当月
     */
    @GetMapping("/cost-summary")
    @PreAuthorize("hasAuthority('report:analysis')")
    public Result<ProductionCostSummaryView> summary(@RequestParam(required = false) String period) {
        return Result.ok(service.summary(period));
    }
}
