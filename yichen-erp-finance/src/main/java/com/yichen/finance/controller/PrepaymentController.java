package com.yichen.finance.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.finance.dto.PrepaymentApplyRequest;
import com.yichen.finance.dto.PrepaymentBalanceRow;
import com.yichen.finance.dto.PrepaymentSaveRequest;
import com.yichen.finance.dto.PrepaymentView;
import com.yichen.finance.entity.FinPrepayment;
import com.yichen.finance.service.PrepaymentService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;

/**
 * 预付款（M64）：登记 → 冲抵应付 → 作废（未冲抵）/ 作废冲抵（在核销记录上操作）
 * <p>口径见 docs/prepayment-design.md
 */
@RestController
@RequestMapping("/api/v1/finance/prepayments")
@RequiredArgsConstructor
public class PrepaymentController {

    private final PrepaymentService prepaymentService;

    @GetMapping
    @PreAuthorize("hasAuthority('fin:prepayment:view')")
    public Result<IPage<FinPrepayment>> page(@RequestParam(defaultValue = "1") long pageNum,
                                             @RequestParam(defaultValue = "20") long pageSize,
                                             @RequestParam(required = false) Long supplierId,
                                             @RequestParam(required = false) String status,
                                             @RequestParam(required = false) String keyword,
                                             @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                             @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return Result.ok(prepaymentService.page(pageNum, pageSize, supplierId, status, keyword, from, to));
    }

    /** 按供应商汇总的未冲抵余额（当前口径：不回答时点问题） */
    @GetMapping("/balance")
    @PreAuthorize("hasAuthority('fin:prepayment:view')")
    public Result<List<PrepaymentBalanceRow>> balance() {
        return Result.ok(prepaymentService.balance());
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('fin:prepayment:view')")
    public Result<PrepaymentView> detail(@PathVariable Long id) {
        return Result.ok(prepaymentService.detail(id));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('fin:prepayment:create')")
    public Result<FinPrepayment> create(@RequestBody PrepaymentSaveRequest req) {
        return Result.ok(prepaymentService.create(req));
    }

    /** 用预付余额冲抵应付；返回刷新后的详情（含新冲抵记录与剩余可冲额） */
    @PostMapping("/{id}/apply")
    @PreAuthorize("hasAuthority('fin:prepayment:apply')")
    public Result<PrepaymentView> apply(@PathVariable Long id, @RequestBody PrepaymentApplyRequest req) {
        return Result.ok(prepaymentService.apply(id, req));
    }

    /** 作废预付单：只允许未冲抵的；已冲抵请先作废对应冲抵记录 */
    @PostMapping("/{id}/void")
    @PreAuthorize("hasAuthority('fin:prepayment:void')")
    public Result<Void> voidPrepayment(@PathVariable Long id, @RequestParam(required = false) String remark) {
        prepaymentService.voidPrepayment(id, remark);
        return Result.ok(null);
    }
}
