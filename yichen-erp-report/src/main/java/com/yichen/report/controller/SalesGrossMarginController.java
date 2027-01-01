package com.yichen.report.controller;

import com.yichen.common.Result;
import com.yichen.report.dto.SalesGrossMarginResponse;
import com.yichen.report.service.SalesGrossMarginService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;

/**
 * 销售毛利分析（M140，设计见 {@code docs/sales-gross-margin-design.md}）。
 *
 * <p>权限复用 {@code report:analysis}：报表页九个端点一直挂在同一个权限码下（`router/index.ts` 同款），
 * 为一个新报表新开权限码要连带改路由、菜单、角色授权三处（坑 49/62），收益为零。</p>
 *
 * <p><b>不做导出</b>：这张表的核心信息在「缺成本计数」「未分派」「毛利率 null」这些标记上，
 * CSV 拍平后用户只会看到一堆 0，反而更容易误判。要文件时走页面截图或后续单独设计。</p>
 */
@RestController
@RequestMapping("/api/v1/reports")
@RequiredArgsConstructor
public class SalesGrossMarginController {

    private final SalesGrossMarginService marginService;

    /**
     * @param from      起始日（按出库日期/退货日期归期，不是 created_time）
     * @param to        截止日，空则今天；晚于今天就按今天算（不做未来区间）
     * @param dimension CUSTOMER / MATERIAL / SALESMAN / PRICE_SOURCE，空则按客户
     * @param keyword   按维度编码或名称过滤（只影响展示，不影响合计）
     */
    @GetMapping("/sales-gross-margin")
    @PreAuthorize("hasAuthority('report:analysis')")
    public Result<SalesGrossMarginResponse> margin(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String dimension,
            @RequestParam(required = false) String keyword) {
        return Result.ok(marginService.margin(from, to, dimension, keyword));
    }
}
