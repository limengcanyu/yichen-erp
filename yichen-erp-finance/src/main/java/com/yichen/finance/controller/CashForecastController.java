package com.yichen.finance.controller;

import com.yichen.common.Result;
import com.yichen.finance.dto.CashForecastView;
import com.yichen.finance.service.CashForecastService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;

/**
 * 资金计划（M143，设计见 {@code docs/cash-forecast-design.md}）。
 *
 * <p>只读端点：把未结应收/应付、未动作票据按到期日排进七个时间桶，叠加起点现金余额，给出逐桶累计头寸与缺口。
 * {@code days} 只影响明细展开范围，汇总永远是全量。
 */
@RestController
@RequestMapping("/api/v1/finance/cash-forecast")
@RequiredArgsConstructor
public class CashForecastController {

    private final CashForecastService service;

    @GetMapping
    @PreAuthorize("hasAuthority('fin:cashforecast')")
    public Result<CashForecastView> forecast(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf,
            @RequestParam(required = false) Boolean includeOverdue,
            @RequestParam(required = false) Integer days) {
        return Result.ok(service.forecast(asOf, includeOverdue, days));
    }
}
