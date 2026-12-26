package com.yichen.finance.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.finance.dto.ReceiptRunCandidates;
import com.yichen.finance.dto.ReceiptRunSaveRequest;
import com.yichen.finance.entity.FinReceiptRun;
import com.yichen.finance.service.ReceiptRunService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;

/**
 * 应收收款排程与批量收款（M102）。设计见 {@code docs/receipt-run-design.md}。
 *
 * <p>权限两个：{@code fin:receipt-run:view} 看排程与批次，{@code fin:receipt-run:manage} 建批/执行/作废/删除。
 */
@RestController
@RequestMapping("/api/v1/finance/receipt-run")
@RequiredArgsConstructor
public class ReceiptRunController {

    private final ReceiptRunService service;

    @GetMapping("/candidates")
    @PreAuthorize("hasAuthority('fin:receipt-run:view')")
    public Result<ReceiptRunCandidates> candidates(@RequestParam(required = false) LocalDate dueFrom,
                                                   @RequestParam(required = false) LocalDate dueTo,
                                                   @RequestParam(required = false) Long customerId,
                                                   @RequestParam(required = false) Boolean includeOverdue) {
        return Result.ok(service.candidates(dueFrom, dueTo, customerId, includeOverdue));
    }

    @GetMapping
    @PreAuthorize("hasAuthority('fin:receipt-run:view')")
    public Result<IPage<FinReceiptRun>> page(@RequestParam(defaultValue = "1") long pageNum,
                                             @RequestParam(defaultValue = "20") long pageSize,
                                             @RequestParam(required = false) String status,
                                             @RequestParam(required = false) Long customerId,
                                             @RequestParam(required = false) LocalDate receiptFrom,
                                             @RequestParam(required = false) LocalDate receiptTo,
                                             @RequestParam(required = false) String keyword) {
        return Result.ok(service.page(pageNum, pageSize, status, customerId, receiptFrom, receiptTo, keyword));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('fin:receipt-run:view')")
    public Result<FinReceiptRun> detail(@PathVariable Long id) {
        return Result.ok(service.detail(id));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('fin:receipt-run:manage')")
    public Result<FinReceiptRun> create(@RequestBody ReceiptRunSaveRequest req) {
        return Result.ok(service.create(req));
    }

    @PostMapping("/{id}/post")
    @PreAuthorize("hasAuthority('fin:receipt-run:manage')")
    public Result<FinReceiptRun> post(@PathVariable Long id) {
        return Result.ok(service.post(id));
    }

    @PostMapping("/{id}/void")
    @PreAuthorize("hasAuthority('fin:receipt-run:manage')")
    public Result<FinReceiptRun> voidRun(@PathVariable Long id,
                                         @RequestParam(required = false) String remark) {
        return Result.ok(service.voidRun(id, remark));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('fin:receipt-run:manage')")
    public Result<Void> delete(@PathVariable Long id) {
        service.delete(id);
        return Result.ok();
    }

    /** 收款方式下拉（与 Service 的 METHODS 单一来源，避免前端写死一份） */
    @GetMapping("/methods")
    @PreAuthorize("hasAuthority('fin:receipt-run:view')")
    public Result<List<String>> methods() {
        return Result.ok(ReceiptRunService.methods());
    }
}
