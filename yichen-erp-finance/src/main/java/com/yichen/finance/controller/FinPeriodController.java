package com.yichen.finance.controller;

import com.yichen.common.Result;
import com.yichen.finance.dto.PeriodActionRequest;
import com.yichen.finance.dto.PeriodView;
import com.yichen.finance.service.FinPeriodService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 会计期间关账：列表 / 关账 / 反关账（反关必须填原因，且只能反最近一个已关期间）
 */
@RestController
@RequestMapping("/api/v1/finance/periods")
@RequiredArgsConstructor
public class FinPeriodController {

    private final FinPeriodService periodService;

    @GetMapping
    @PreAuthorize("hasAuthority('fin:period')")
    public Result<List<PeriodView>> list() {
        return Result.ok(periodService.list());
    }

    @PostMapping("/{period}/close")
    @PreAuthorize("hasAuthority('fin:period:close')")
    public Result<PeriodView> close(@PathVariable String period,
                                    @RequestBody(required = false) PeriodActionRequest req) {
        return Result.ok(periodService.close(period, req == null ? null : req.getRemark()));
    }

    @PostMapping("/{period}/reopen")
    @PreAuthorize("hasAuthority('fin:period:reopen')")
    public Result<PeriodView> reopen(@PathVariable String period,
                                     @RequestBody(required = false) PeriodActionRequest req) {
        return Result.ok(periodService.reopen(period, req == null ? null : req.getReason()));
    }
}
