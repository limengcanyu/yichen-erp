package com.yichen.report.controller;

import com.yichen.common.Result;
import com.yichen.report.dto.SubcontractSettlementLine;
import com.yichen.report.dto.SubcontractSettlementResponse;
import com.yichen.report.service.SubcontractSettlementService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;

/**
 * 委外加工费结算（M62）。全部只读，付款与核销仍走财务「应付账款」页。
 *
 * <p>与 M61 共用一个 {@code @RequestMapping} 前缀与同一个权限码 {@code report:analysis}：
 * 同一业务对象、同一页面（第三个 tab），不新增权限与路由（坑 49/62）。
 */
@RestController
@RequestMapping("/api/v1/reports/subcontract")
@RequiredArgsConstructor
public class SubcontractSettlementController {

    private final SubcontractSettlementService subcontractSettlementService;

    /** 按供应商汇总：应计 / 已付 / 未付 / 逾期 + 体检三项。 */
    @GetMapping("/settlement")
    @PreAuthorize("hasAuthority('report:analysis')")
    public Result<SubcontractSettlementResponse> settlement(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf,
            @RequestParam(required = false) Long supplierId,
            @RequestParam(defaultValue = "false") boolean onlyUnpaid) {
        return Result.ok(subcontractSettlementService.summary(asOf, supplierId, onlyUnpaid));
    }

    /** 某供应商的收货单明细（下钻）。 */
    @GetMapping("/settlement/lines")
    @PreAuthorize("hasAuthority('report:analysis')")
    public Result<List<SubcontractSettlementLine>> settlementLines(
            @RequestParam Long supplierId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf) {
        return Result.ok(subcontractSettlementService.lines(supplierId, asOf));
    }
}
