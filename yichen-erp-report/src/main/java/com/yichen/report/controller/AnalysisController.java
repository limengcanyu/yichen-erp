package com.yichen.report.controller;

import com.yichen.common.Result;
import com.yichen.finance.dto.AgingDetailRow;
import com.yichen.finance.dto.AgingSummary;
import com.yichen.report.dto.PriceTrendResponse;
import com.yichen.report.dto.TurnoverResponse;
import com.yichen.report.service.AnalysisService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 经营分析报表
 *
 * <p>账龄表（M50）由财务模块的 {@code AgingService} 实现，本控制器只做入口与权限。
 * 为什么不放在 {@code /finance/aging}：账龄页一直挂在「经营分析」菜单下、权限是
 * {@code report:analysis}，换路径就得同时改路由、菜单、权限三处（坑 49），而收益为零。
 * <b>一套口径、一个端点、一个页面</b>比「财务报表都归财务模块」的形式更重要。
 */
@RestController
@RequestMapping("/api/v1/reports")
@RequiredArgsConstructor
public class AnalysisController {

    private final AnalysisService analysisService;

    /**
     * 应收应付账龄汇总。
     *
     * <p>口径见 docs/ar-ap-aging-design.md。{@code total} 是「当前筛选结果的合计」，
     * 被 keyword / minOutstanding / onlyOverdue 过滤掉的行不计入。
     */
    @GetMapping("/aging")
    @PreAuthorize("hasAuthority('report:analysis')")
    public Result<AgingSummary> aging(
            @RequestParam(required = false) String type,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf,
            @RequestParam(required = false) String basis,
            @RequestParam(required = false) Long partnerId,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) BigDecimal minOutstanding,
            @RequestParam(required = false) Boolean onlyOverdue) {
        return Result.ok(analysisService.aging(type, asOf, basis, partnerId, keyword, minOutstanding, onlyOverdue));
    }

    /** 账龄明细：某个往来单位在截止日的未结单据（点汇总行展开）。 */
    @GetMapping("/aging/detail")
    @PreAuthorize("hasAuthority('report:analysis')")
    public Result<List<AgingDetailRow>> agingDetail(
            @RequestParam(required = false) String type,
            @RequestParam Long partnerId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf,
            @RequestParam(required = false) String basis) {
        return Result.ok(analysisService.agingDetail(type, partnerId, asOf, basis));
    }

    @GetMapping("/purchase-price")
    @PreAuthorize("hasAuthority('report:analysis')")
    public Result<PriceTrendResponse> purchasePrice(
            @RequestParam Long materialId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return Result.ok(analysisService.purchasePrice(materialId, from, to));
    }

    @GetMapping("/inventory-turnover")
    @PreAuthorize("hasAuthority('report:analysis')")
    public Result<TurnoverResponse> turnover(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return Result.ok(analysisService.turnover(from, to));
    }
}
