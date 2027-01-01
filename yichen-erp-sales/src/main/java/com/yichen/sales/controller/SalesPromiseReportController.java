package com.yichen.sales.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.sales.dto.PromiseAttainmentView;
import com.yichen.sales.dto.PromiseLineView;
import com.yichen.sales.service.SalesPromiseReportService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;

/**
 * 销售承诺履约（M29）：达成率汇总 + 承诺逾期/临期清单。
 *
 * <p>两个接口都是只读报表，不落库；权限与销售订单页一致（{@code sales:order}），
 * 因为它展示的就是销售订单的行级数据。
 */
@RestController
@RequestMapping("/api/v1/sales/promises")
@RequiredArgsConstructor
public class SalesPromiseReportController {

    private final SalesPromiseReportService reportService;

    /**
     * 履约达成率汇总（M29 / M141）。
     *
     * <p>区间按所选<b>基准日</b>归集：{@code REQUEST} 客户要求日（默认不传时按 {@code COMMIT} 保持既有契约）、
     * {@code COMMIT} 我方承诺日。{@code dimension} 非 {@code NONE} 时额外回维度聚合行。
     */
    @GetMapping("/attainment")
    @PreAuthorize("hasAuthority('sales:order')")
    public Result<PromiseAttainmentView> attainment(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String basis,
            @RequestParam(required = false) String dimension,
            @RequestParam(required = false) String keyword) {
        return Result.ok(reportService.attainment(from, to, basis, dimension, keyword));
    }

    /** 承诺行清单：只回未结案的承诺行（OVERDUE 默认 / DUE_SOON / OPEN / ALL），逾期天数按所选基准算 */
    @GetMapping("/lines")
    @PreAuthorize("hasAuthority('sales:order')")
    public Result<IPage<PromiseLineView>> lines(
            @RequestParam(defaultValue = "OVERDUE") String status,
            @RequestParam(required = false) Integer dueSoonDays,
            @RequestParam(defaultValue = "1") long pageNum,
            @RequestParam(defaultValue = "20") long pageSize,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String basis) {
        return Result.ok(reportService.lines(status, dueSoonDays, pageNum, pageSize, keyword, basis));
    }
}
