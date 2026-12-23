package com.yichen.finance.controller;

import com.yichen.common.Result;
import com.yichen.finance.dto.ClosingView;
import com.yichen.finance.dto.PeriodActionRequest;
import com.yichen.finance.dto.PeriodCloseCheckView;
import com.yichen.finance.dto.PeriodView;
import com.yichen.finance.service.FinPeriodService;
import com.yichen.finance.service.PeriodCloseChecklistService;
import com.yichen.finance.service.ProfitTransferService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 会计期间：列表 / 关账 / 反关账 / 结转损益 / 反结转损益
 * <p>顺序固定：关账 → 结转；要改已结转期间的账走「反关账 → 反结转 → 改账 → 关账 → 再结转」。
 */
@RestController
@RequestMapping("/api/v1/finance/periods")
@RequiredArgsConstructor
public class FinPeriodController {

    private final FinPeriodService periodService;
    private final ProfitTransferService profitTransferService;
    private final PeriodCloseChecklistService checklistService;

    @GetMapping
    @PreAuthorize("hasAuthority('fin:period')")
    public Result<List<PeriodView>> list() {
        return Result.ok(periodService.list());
    }

    /**
     * 关账前检查清单（M58）：BLOCK 必须先修，WARN 可填原因放行。
     * <p>这是「时点快照」，只用于告诉用户现在有什么；关账时服务端会在事务内重跑（设计 D3）。
     */
    @GetMapping("/{period}/checks")
    @PreAuthorize("hasAuthority('fin:period')")
    public Result<PeriodCloseCheckView> checks(@PathVariable String period) {
        return Result.ok(checklistService.check(period));
    }

    @PostMapping("/{period}/close")
    @PreAuthorize("hasAuthority('fin:period:close')")
    public Result<PeriodView> close(@PathVariable String period,
                                    @RequestBody(required = false) PeriodActionRequest req) {
        return Result.ok(periodService.close(period,
                req == null ? null : req.getRemark(),
                req != null && Boolean.TRUE.equals(req.getForce()),
                req == null ? null : req.getForceReason()));
    }

    @PostMapping("/{period}/reopen")
    @PreAuthorize("hasAuthority('fin:period:reopen')")
    public Result<PeriodView> reopen(@PathVariable String period,
                                     @RequestBody(required = false) PeriodActionRequest req) {
        return Result.ok(periodService.reopen(period, req == null ? null : req.getReason()));
    }

    @PostMapping("/{period}/closing")
    @PreAuthorize("hasAuthority('fin:period:closing')")
    public Result<ClosingView> transfer(@PathVariable String period) {
        return Result.ok(profitTransferService.transfer(period));
    }

    @PostMapping("/{period}/closing/rollback")
    @PreAuthorize("hasAuthority('fin:period:closing')")
    public Result<ClosingView> rollbackClosing(@PathVariable String period) {
        return Result.ok(profitTransferService.rollback(period));
    }
}
