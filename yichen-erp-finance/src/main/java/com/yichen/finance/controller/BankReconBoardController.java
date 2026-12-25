package com.yichen.finance.controller;

import com.yichen.common.Result;
import com.yichen.finance.dto.BankReconBoardSummaryView;
import com.yichen.finance.dto.BankReconMatrixView;
import com.yichen.finance.dto.BankReconOpenItemsView;
import com.yichen.finance.service.BankReconBoardService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 银行对账看板（M82）：月结矩阵 + 指标卡 + 未达明细，<b>三个接口全部只读</b>。
 *
 * <p>权限只有一个只读码 {@code fin:bank-recon:report}：看板是给财务经理/审计看总览的，
 * 不该顺带授予 {@code fin:bank-recon:create} / {@code :action} 的录单与勾对能力（D9）。</p>
 *
 * <p>勾对动作仍在 M81 的「银行对账」页：那边带完整守卫（草稿才可改、已确认要重开、一对一唯一索引），
 * 在只读页再开一个写入口，守卫就要写两份（D5）。</p>
 */
@RestController
@RequestMapping("/api/v1/finance/bank-recon/board")
@RequiredArgsConstructor
public class BankReconBoardController {

    private final BankReconBoardService service;

    /** 月结矩阵：行 = 银行科目，列 = 最近 months 个月（末列当月），格状态 OK/MISMATCH/DRAFT/MISSING/CURRENT */
    @GetMapping("/matrix")
    @PreAuthorize("hasAuthority('fin:bank-recon:report')")
    public Result<BankReconMatrixView> matrix(@RequestParam(required = false) String accountCode,
                                              @RequestParam(required = false) Integer months) {
        return Result.ok(service.matrix(accountCode, months));
    }

    /** 指标卡：本期已确认 / 逾期未对账 / 未达条数与金额 / 最老未达（跟账户筛选走，D8） */
    @GetMapping("/summary")
    @PreAuthorize("hasAuthority('fin:bank-recon:report')")
    public Result<BankReconBoardSummaryView> summary(@RequestParam(required = false) String accountCode,
                                                     @RequestParam(required = false) Integer months) {
        return Result.ok(service.summary(accountCode, months));
    }

    /** 未达明细：某账户某个已确认期间的冻结快照，含账龄、三条归因标记与首次出现期间 */
    @GetMapping("/open-items")
    @PreAuthorize("hasAuthority('fin:bank-recon:report')")
    public Result<BankReconOpenItemsView> openItems(@RequestParam String accountCode,
                                                    @RequestParam(required = false) String period) {
        return Result.ok(service.openItems(accountCode, period));
    }
}
