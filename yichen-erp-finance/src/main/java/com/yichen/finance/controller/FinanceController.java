package com.yichen.finance.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.finance.dto.SubjectBalanceRow;
import com.yichen.finance.dto.VoucherDetailResponse;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.service.FinanceService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;

/**
 * 财务凭证查询/冲销 + 科目余额表（记账由业务审核自动触发，不开放手工建单）
 */
@RestController
@RequestMapping("/api/v1/finance")
@RequiredArgsConstructor
public class FinanceController {

    private final FinanceService financeService;

    @GetMapping("/vouchers")
    @PreAuthorize("hasAuthority('fin:voucher')")
    public Result<IPage<FinVoucher>> list(@RequestParam(defaultValue = "1") long pageNum,
                                          @RequestParam(defaultValue = "20") long pageSize,
                                          @RequestParam(required = false) String keyword,
                                          @RequestParam(required = false) String bizType,
                                          @RequestParam(required = false) String status) {
        return Result.ok(financeService.page(pageNum, pageSize, keyword, bizType, status));
    }

    @GetMapping("/vouchers/{id}")
    @PreAuthorize("hasAuthority('fin:voucher')")
    public Result<VoucherDetailResponse> detail(@PathVariable Long id) {
        return Result.ok(financeService.detail(id));
    }

    @PostMapping("/vouchers/{id}/void")
    @PreAuthorize("hasAuthority('fin:voucher:void')")
    public Result<Void> voidVoucher(@PathVariable Long id) {
        financeService.voidVoucher(id);
        return Result.ok();
    }

    @GetMapping("/reports/subject-balance")
    @PreAuthorize("hasAuthority('fin:report')")
    public Result<List<SubjectBalanceRow>> subjectBalance(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return Result.ok(financeService.subjectBalance(from, to));
    }
}
