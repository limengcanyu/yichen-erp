package com.yichen.report.controller;

import com.yichen.common.Result;
import com.yichen.report.dto.SupplierPerformanceResponse;
import com.yichen.report.service.SupplierPerformanceService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;

/**
 * 供应商绩效评分卡（M137，设计见 {@code docs/supplier-performance-design.md}）。
 *
 * <p>权限复用 {@code report:analysis}：报表页六个端点一直挂在同一个权限码下（`router/index.ts` 同款），
 * 为一个新报表新开权限码要连带改路由、菜单、角色授权三处（坑 49），收益为零。</p>
 *
 * <p>本端点<b>不做导出</b>：这张表的每一行都带下钻明细（逾期行 / 偏差行），CSV 拍平会丢掉
 * 「为什么判逾期」，需要文件时走页面截图或后续单独设计。</p>
 */
@RestController
@RequestMapping("/api/v1/reports")
@RequiredArgsConstructor
public class SupplierPerformanceController {

    private final SupplierPerformanceService performanceService;

    /**
     * @param from       起始日（按入库日期/退货日期/交期归期），空则最近 90 天
     * @param to         截止日，空则今天；晚于今天就按今天算（不做未来区间）
     * @param supplierId 只看一个供应商，空则全部
     */
    @GetMapping("/supplier-performance")
    @PreAuthorize("hasAuthority('report:analysis')")
    public Result<SupplierPerformanceResponse> performance(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) Long supplierId) {
        return Result.ok(performanceService.performance(from, to, supplierId));
    }
}
