package com.yichen.finance.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.finance.dto.BankIgnoreRequest;
import com.yichen.finance.dto.BankMatchRequest;
import com.yichen.finance.dto.BankReconciliationView;
import com.yichen.finance.dto.BankStatementDetailView;
import com.yichen.finance.dto.BankStatementLineRequest;
import com.yichen.finance.dto.BankStatementSaveRequest;
import com.yichen.finance.dto.BankVoucherLineView;
import com.yichen.finance.entity.FinAccount;
import com.yichen.finance.entity.FinBankStatement;
import com.yichen.finance.entity.FinBankStatementLine;
import com.yichen.finance.service.BankReconciliationService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;

/**
 * 银行存款对账（M81）：对账单维护 + 流水勾对 + 余额调节表。
 *
 * <p>权限三档：{@code fin:bank-recon} 页面与查询、{@code fin:bank-recon:create} 建单/改单/行维护、
 * {@code fin:bank-recon:action} 匹配/取消/忽略/确认/重开。</p>
 *
 * <p>本模块一行凭证都不出（D13）：对账是旁路校验，差异修正走既有手工凭证。</p>
 */
@RestController
@RequestMapping("/api/v1/finance/bank-recon")
@RequiredArgsConstructor
public class BankReconciliationController {

    private final BankReconciliationService service;

    // ------------------------------------------------------------------ 查询

    @GetMapping("/statements")
    @PreAuthorize("hasAuthority('fin:bank-recon')")
    public Result<IPage<FinBankStatement>> page(@RequestParam(defaultValue = "1") long pageNum,
                                                @RequestParam(defaultValue = "20") long pageSize,
                                                @RequestParam(required = false) String accountCode,
                                                @RequestParam(required = false) String period,
                                                @RequestParam(required = false) String status,
                                                @RequestParam(required = false) String keyword) {
        return Result.ok(service.page(pageNum, pageSize, accountCode, period, status, keyword));
    }

    @GetMapping("/statements/{id}")
    @PreAuthorize("hasAuthority('fin:bank-recon')")
    public Result<BankStatementDetailView> detail(@PathVariable Long id) {
        return Result.ok(service.detail(id));
    }

    /** 对账账户下拉：银行存款科目（1002 前缀、资产类、启用） */
    @GetMapping("/accounts")
    @PreAuthorize("hasAuthority('fin:bank-recon')")
    public Result<List<FinAccount>> accounts() {
        return Result.ok(service.accountOptions());
    }

    /** 余额调节表：不传 statementId 时取该账户 period ≤ asOf 月的最后一张已确认对账单 */
    @GetMapping("/reconciliation")
    @PreAuthorize("hasAuthority('fin:bank-recon')")
    public Result<BankReconciliationView> reconciliation(
            @RequestParam(required = false) String accountCode,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf,
            @RequestParam(required = false) Long statementId) {
        return Result.ok(service.reconciliation(accountCode, asOf, statementId));
    }

    // ------------------------------------------------------------------ 对账单维护

    @PostMapping("/statements")
    @PreAuthorize("hasAuthority('fin:bank-recon:create')")
    public Result<BankStatementDetailView> create(@RequestBody BankStatementSaveRequest req) {
        return Result.ok(service.create(req));
    }

    @PutMapping("/statements/{id}")
    @PreAuthorize("hasAuthority('fin:bank-recon:create')")
    public Result<FinBankStatement> update(@PathVariable Long id, @RequestBody BankStatementSaveRequest req) {
        return Result.ok(service.update(id, req));
    }

    @DeleteMapping("/statements/{id}")
    @PreAuthorize("hasAuthority('fin:bank-recon:create')")
    public Result<Void> delete(@PathVariable Long id) {
        service.delete(id);
        return Result.ok(null);
    }

    @PostMapping("/statements/{id}/lines")
    @PreAuthorize("hasAuthority('fin:bank-recon:create')")
    public Result<BankStatementDetailView> addLine(@PathVariable Long id,
                                                   @RequestBody BankStatementLineRequest req) {
        return Result.ok(service.addLine(id, req));
    }

    @PutMapping("/statements/{id}/lines/{lineId}")
    @PreAuthorize("hasAuthority('fin:bank-recon:create')")
    public Result<BankStatementDetailView> updateLine(@PathVariable Long id, @PathVariable Long lineId,
                                                      @RequestBody BankStatementLineRequest req) {
        return Result.ok(service.updateLine(id, lineId, req));
    }

    @DeleteMapping("/statements/{id}/lines/{lineId}")
    @PreAuthorize("hasAuthority('fin:bank-recon:create')")
    public Result<BankStatementDetailView> deleteLine(@PathVariable Long id, @PathVariable Long lineId) {
        return Result.ok(service.deleteLine(id, lineId));
    }

    // ------------------------------------------------------------------ 匹配

    /** 自动匹配：逐行独立事务，冲突只计数不整单回滚（D14） */
    @PostMapping("/statements/{id}/auto-match")
    @PreAuthorize("hasAuthority('fin:bank-recon:action')")
    public Result<BankReconciliationService.MatchResult> autoMatch(
            @PathVariable Long id, @RequestParam(required = false) Integer windowDays) {
        return Result.ok(service.autoMatch(id, windowDays));
    }

    /** 手工匹配候选：窗口内、同方向、金额相等、未被占用的现金分录 */
    @GetMapping("/statements/{id}/lines/{lineId}/candidates")
    @PreAuthorize("hasAuthority('fin:bank-recon')")
    public Result<List<BankVoucherLineView>> candidates(@PathVariable Long id, @PathVariable Long lineId,
                                                        @RequestParam(required = false) Integer windowDays) {
        return Result.ok(service.candidates(id, lineId, windowDays));
    }

    @PostMapping("/statements/{id}/lines/{lineId}/match")
    @PreAuthorize("hasAuthority('fin:bank-recon:action')")
    public Result<FinBankStatementLine> match(@PathVariable Long id, @PathVariable Long lineId,
                                              @RequestBody BankMatchRequest req) {
        return Result.ok(service.match(id, lineId, req));
    }

    @PostMapping("/statements/{id}/lines/{lineId}/unmatch")
    @PreAuthorize("hasAuthority('fin:bank-recon:action')")
    public Result<FinBankStatementLine> unmatch(@PathVariable Long id, @PathVariable Long lineId) {
        return Result.ok(service.unmatch(id, lineId));
    }

    @PostMapping("/statements/{id}/lines/{lineId}/ignore")
    @PreAuthorize("hasAuthority('fin:bank-recon:action')")
    public Result<FinBankStatementLine> ignore(@PathVariable Long id, @PathVariable Long lineId,
                                               @RequestBody BankIgnoreRequest req) {
        return Result.ok(service.ignore(id, lineId, req));
    }

    @PostMapping("/statements/{id}/lines/{lineId}/unignore")
    @PreAuthorize("hasAuthority('fin:bank-recon:action')")
    public Result<FinBankStatementLine> unignore(@PathVariable Long id, @PathVariable Long lineId) {
        return Result.ok(service.unignore(id, lineId));
    }

    // ------------------------------------------------------------------ 确认 / 重开

    @PostMapping("/statements/{id}/confirm")
    @PreAuthorize("hasAuthority('fin:bank-recon:action')")
    public Result<FinBankStatement> confirm(@PathVariable Long id) {
        return Result.ok(service.confirm(id));
    }

    @PostMapping("/statements/{id}/reopen")
    @PreAuthorize("hasAuthority('fin:bank-recon:action')")
    public Result<FinBankStatement> reopen(@PathVariable Long id, @RequestParam String reason) {
        return Result.ok(service.reopen(id, reason));
    }
}
