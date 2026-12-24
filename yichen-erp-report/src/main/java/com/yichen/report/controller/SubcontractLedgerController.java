package com.yichen.report.controller;

import com.yichen.common.Result;
import com.yichen.report.dto.SubcontractLedgerResponse;
import com.yichen.report.dto.SubcontractOutsideLine;
import com.yichen.report.dto.SubcontractOutsideResponse;
import com.yichen.report.service.SubcontractLedgerService;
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
 * 委外台账 / 在外物资余额（M61）。全部只读。
 *
 * <p>权限复用 {@code report:analysis}——**零新权限码**，所以上线只需改路由 + 侧栏两处（坑 49 只剩两处）。
 */
@RestController
@RequestMapping("/api/v1/reports/subcontract")
@RequiredArgsConstructor
public class SubcontractLedgerController {

    private final SubcontractLedgerService subcontractLedgerService;

    /** 单据台账（分页，一行一单）。 */
    @GetMapping("/ledger")
    @PreAuthorize("hasAuthority('report:analysis')")
    public Result<SubcontractLedgerResponse> ledger(
            @RequestParam(defaultValue = "1") int pageNum,
            @RequestParam(defaultValue = "20") int pageSize,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) Long supplierId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(defaultValue = "false") boolean onlyOpen,
            @RequestParam(defaultValue = "false") boolean hasOutside) {
        return Result.ok(subcontractLedgerService.ledger(pageNum, pageSize, keyword, supplierId, status,
                from, to, onlyOpen, hasOutside));
    }

    /** 在外物资余额（按供应商）+ 1408 对账。 */
    @GetMapping("/outside")
    @PreAuthorize("hasAuthority('report:analysis')")
    public Result<SubcontractOutsideResponse> outside(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf,
            @RequestParam(required = false) Long supplierId) {
        return Result.ok(subcontractLedgerService.outside(asOf, supplierId));
    }

    /** 某供应商的在外明细（下钻，最多 200 行）。 */
    @GetMapping("/outside/lines")
    @PreAuthorize("hasAuthority('report:analysis')")
    public Result<List<SubcontractOutsideLine>> outsideLines(
            @RequestParam Long supplierId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf) {
        return Result.ok(subcontractLedgerService.outsideLines(supplierId, asOf));
    }
}
