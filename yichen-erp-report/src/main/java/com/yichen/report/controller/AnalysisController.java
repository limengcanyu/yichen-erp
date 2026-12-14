package com.yichen.report.controller;

import com.yichen.common.Result;
import com.yichen.report.dto.AgingResponse;
import com.yichen.report.dto.PriceTrendResponse;
import com.yichen.report.dto.TurnoverResponse;
import com.yichen.report.service.AnalysisService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;

/** 经营分析报表 */
@RestController
@RequestMapping("/api/v1/reports")
@RequiredArgsConstructor
public class AnalysisController {

    private final AnalysisService analysisService;

    @GetMapping("/aging")
    @PreAuthorize("hasAuthority('report:analysis')")
    public Result<AgingResponse> aging(
            @RequestParam(defaultValue = "AR") String type,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf) {
        return Result.ok(analysisService.aging(type, asOf));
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
