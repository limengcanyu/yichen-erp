package com.yichen.finance.controller;

import com.yichen.common.Result;
import com.yichen.finance.dto.YearClosingView;
import com.yichen.finance.service.YearClosingService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 年度结转：年末 4103 本年利润 → 4104 未分配利润。
 * <p>不单开页面，前端挂在「会计期间」页的年度区块上（见 docs/year-closing-design.md §2.8）。
 * <p>顺序固定：关账 12 月 → 结转损益 12 月 → 年结；逆向必须是 反年结 → 反结转 → 反关账。
 */
@RestController
@RequestMapping("/api/v1/finance/years")
@RequiredArgsConstructor
public class FinYearController {

    private final YearClosingService yearClosingService;

    @GetMapping
    @PreAuthorize("hasAuthority('fin:period')")
    public Result<List<YearClosingView>> list() {
        return Result.ok(yearClosingService.list());
    }

    @PostMapping("/{year}/closing")
    @PreAuthorize("hasAuthority('fin:period:year')")
    public Result<YearClosingView> closing(@PathVariable Integer year) {
        return Result.ok(yearClosingService.transfer(year));
    }

    @PostMapping("/{year}/closing/rollback")
    @PreAuthorize("hasAuthority('fin:period:year')")
    public Result<YearClosingView> rollback(@PathVariable Integer year) {
        return Result.ok(yearClosingService.rollback(year));
    }
}
