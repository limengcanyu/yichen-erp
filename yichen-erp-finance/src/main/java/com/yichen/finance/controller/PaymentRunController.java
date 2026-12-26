package com.yichen.finance.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.finance.dto.PaymentRunCandidates;
import com.yichen.finance.dto.PaymentRunSaveRequest;
import com.yichen.finance.entity.FinPaymentRun;
import com.yichen.finance.service.PaymentRunService;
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
 * 应付付款排程与批量付款（M101）。设计见 {@code docs/payment-run-design.md}。
 *
 * <p>权限两个：{@code fin:payment-run:view} 看排程与批次，{@code fin:payment-run:manage} 建批/执行/作废/删除。
 */
@RestController
@RequestMapping("/api/v1/finance/payment-run")
@RequiredArgsConstructor
public class PaymentRunController {

    private final PaymentRunService service;

    @GetMapping("/candidates")
    @PreAuthorize("hasAuthority('fin:payment-run:view')")
    public Result<PaymentRunCandidates> candidates(@RequestParam(required = false) LocalDate dueFrom,
                                                   @RequestParam(required = false) LocalDate dueTo,
                                                   @RequestParam(required = false) Long supplierId,
                                                   @RequestParam(required = false) Boolean includeOverdue) {
        return Result.ok(service.candidates(dueFrom, dueTo, supplierId, includeOverdue));
    }

    @GetMapping
    @PreAuthorize("hasAuthority('fin:payment-run:view')")
    public Result<IPage<FinPaymentRun>> page(@RequestParam(defaultValue = "1") long pageNum,
                                             @RequestParam(defaultValue = "20") long pageSize,
                                             @RequestParam(required = false) String status,
                                             @RequestParam(required = false) Long supplierId,
                                             @RequestParam(required = false) LocalDate payFrom,
                                             @RequestParam(required = false) LocalDate payTo,
                                             @RequestParam(required = false) String keyword) {
        return Result.ok(service.page(pageNum, pageSize, status, supplierId, payFrom, payTo, keyword));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('fin:payment-run:view')")
    public Result<FinPaymentRun> detail(@PathVariable Long id) {
        return Result.ok(service.detail(id));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('fin:payment-run:manage')")
    public Result<FinPaymentRun> create(@RequestBody PaymentRunSaveRequest req) {
        return Result.ok(service.create(req));
    }

    @PostMapping("/{id}/post")
    @PreAuthorize("hasAuthority('fin:payment-run:manage')")
    public Result<FinPaymentRun> post(@PathVariable Long id) {
        return Result.ok(service.post(id));
    }

    @PostMapping("/{id}/void")
    @PreAuthorize("hasAuthority('fin:payment-run:manage')")
    public Result<FinPaymentRun> voidRun(@PathVariable Long id,
                                         @RequestParam(required = false) String remark) {
        return Result.ok(service.voidRun(id, remark));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('fin:payment-run:manage')")
    public Result<Void> delete(@PathVariable Long id) {
        service.delete(id);
        return Result.ok();
    }

    /** 结算方式下拉（与 Service 的 METHODS 单一来源，避免前端写死一份） */
    @GetMapping("/methods")
    @PreAuthorize("hasAuthority('fin:payment-run:view')")
    public Result<List<String>> methods() {
        return Result.ok(PaymentRunService.methods());
    }
}
