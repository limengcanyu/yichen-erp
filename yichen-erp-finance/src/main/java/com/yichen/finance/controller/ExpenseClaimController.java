package com.yichen.finance.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.finance.dto.ExpenseClaimOptionsView;
import com.yichen.finance.dto.ExpenseClaimPayRequest;
import com.yichen.finance.dto.ExpenseClaimReverseRequest;
import com.yichen.finance.dto.ExpenseClaimSaveRequest;
import com.yichen.finance.dto.ExpenseClaimView;
import com.yichen.finance.entity.FinExpenseClaim;
import com.yichen.finance.service.ExpenseClaimService;
import com.yichen.workflow.dto.ApprovalActionRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;

/**
 * 期间费用报销单（M77）：建单 → 提交审批 → 审核通过记账 → 付款。
 * <p>口径见 docs/expense-claim-design.md：费用科目只能 6 开头、贷方三选一封闭、
 * 凭证日期取 claim_date、UNPAID 付款是第二次记账。</p>
 */
@RestController
@RequestMapping("/api/v1/finance/expense-claims")
@RequiredArgsConstructor
public class ExpenseClaimController {

    private final ExpenseClaimService claimService;

    @GetMapping
    @PreAuthorize("hasAuthority('fin:expense')")
    public Result<IPage<FinExpenseClaim>> page(@RequestParam(defaultValue = "1") long pageNum,
                                               @RequestParam(defaultValue = "20") long pageSize,
                                               @RequestParam(required = false) String status,
                                               @RequestParam(required = false) String expenseType,
                                               @RequestParam(required = false) String keyword,
                                               @RequestParam(required = false)
                                               @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                               @RequestParam(required = false)
                                               @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                                               @RequestParam(required = false) Boolean onlySubmitted) {
        return Result.ok(claimService.page(pageNum, pageSize, status, expenseType, keyword, from, to,
                onlySubmitted));
    }

    /** 下拉字典：费用科目（6 开头启用 EXPENSE）+ 类别 + 支付方式，新建抽屉打开时取一次 */
    @GetMapping("/options")
    @PreAuthorize("hasAuthority('fin:expense')")
    public Result<ExpenseClaimOptionsView> options() {
        return Result.ok(claimService.options());
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('fin:expense')")
    public Result<ExpenseClaimView> detail(@PathVariable Long id) {
        return Result.ok(claimService.detail(id));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('fin:expense')")
    public Result<FinExpenseClaim> create(@RequestBody ExpenseClaimSaveRequest req) {
        return Result.ok(claimService.create(req));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('fin:expense')")
    public Result<ExpenseClaimView> update(@PathVariable Long id, @RequestBody ExpenseClaimSaveRequest req) {
        return Result.ok(claimService.update(id, req));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('fin:expense')")
    public Result<Void> delete(@PathVariable Long id) {
        claimService.delete(id);
        return Result.ok(null);
    }

    @PostMapping("/{id}/submit")
    @PreAuthorize("hasAuthority('fin:expense')")
    public Result<Void> submit(@PathVariable Long id) {
        claimService.submit(id);
        return Result.ok(null);
    }

    /** 通过：有在途流程走流程（需要 pin 到当前步骤角色），没有流程直接落地记账 */
    @PostMapping("/{id}/approve")
    @PreAuthorize("hasAuthority('fin:expense:audit')")
    public Result<Void> approve(@PathVariable Long id) {
        claimService.approve(id);
        return Result.ok(null);
    }

    @PostMapping("/{id}/reject")
    @PreAuthorize("hasAuthority('fin:expense:audit')")
    public Result<Void> reject(@PathVariable Long id,
                               @RequestBody(required = false) ApprovalActionRequest req) {
        claimService.reject(id, req == null ? null : req.getComment());
        return Result.ok(null);
    }

    @PostMapping("/{id}/pay")
    @PreAuthorize("hasAuthority('fin:expense:pay')")
    public Result<ExpenseClaimView> pay(@PathVariable Long id,
                                        @RequestBody(required = false) ExpenseClaimPayRequest req) {
        return Result.ok(claimService.pay(id, req));
    }

    /**
     * 红冲（M78）：另出反向凭证 + 单据置 REVERSED，不 void 原凭证。
     * <p>已审核（挂账）/ 已付款才可红冲；付款红冲只对「UNPAID 且已付款」的单生成。</p>
     */
    @PostMapping("/{id}/reverse")
    @PreAuthorize("hasAuthority('fin:expense:reverse')")
    public Result<ExpenseClaimView> reverse(@PathVariable Long id,
                                            @RequestBody(required = false) ExpenseClaimReverseRequest req) {
        return Result.ok(claimService.reverse(id, req == null ? null : req.getReason()));
    }
}
