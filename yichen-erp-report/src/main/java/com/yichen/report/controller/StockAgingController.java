package com.yichen.report.controller;

import com.yichen.common.Result;
import com.yichen.report.dto.StockAgingResponse;
import com.yichen.report.service.StockAgingService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;

/**
 * 存货库龄与呆滞分析（M72）。单接口：一次回放给出明细 + 六档汇总 + 两套合计。
 *
 * <p>权限复用 {@code report:analysis}（零新权限码，见 AGENTS.md 坑 62）。</p>
 *
 * <p>参数分两组，语义不同（设计 D7）：<b>范围</b> = {@code warehouseId + keyword}，改它会改变台账合计；
 * <b>视图</b> = {@code bucket + idleTag + sort + pageNum/pageSize}，改它不影响台账合计。</p>
 */
@RestController
@RequestMapping("/api/v1/reports/stock")
@RequiredArgsConstructor
public class StockAgingController {

    private final StockAgingService stockAgingService;

    /**
     * @param asOf 只允许今天（不传默认今天）；传历史/未来日期报 10001
     */
    @GetMapping("/aging")
    @PreAuthorize("hasAuthority('report:analysis')")
    public Result<StockAgingResponse> aging(
            @RequestParam(required = false) Long warehouseId,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String bucket,
            @RequestParam(required = false) String idleTag,
            @RequestParam(required = false) String sort,
            @RequestParam(required = false) Integer pageNum,
            @RequestParam(required = false) Integer pageSize,
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf) {
        return Result.ok(stockAgingService.aging(warehouseId, keyword, bucket, idleTag,
                sort, pageNum, pageSize, asOf));
    }
}
