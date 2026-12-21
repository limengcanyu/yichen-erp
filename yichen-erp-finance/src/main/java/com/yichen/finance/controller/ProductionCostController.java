package com.yichen.finance.controller;

import com.yichen.common.Result;
import com.yichen.finance.dto.BackfillResult;
import com.yichen.finance.service.ProductionBackfillService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 生产存货成本维护接口（M41）。
 *
 * <p>只做一件事：把 M41 上线前发生、当时没有记账的 MES 完工/领料流水补上凭证。
 * 日常的完工/领料记账是 MES 推送时同事务完成的，不经过这里。
 */
@RestController
@RequestMapping("/api/v1/finance/production")
@RequiredArgsConstructor
public class ProductionCostController {

    private final ProductionBackfillService backfillService;

    /**
     * 历史生产流水补账。
     *
     * <p>幂等：可重复调用，已记账的记录只会被计进 {@code existed}。
     * 落在已关账期间的记录计进 {@code skippedPeriodClosed}，不自动反关账。
     * 权限用 {@code fin:period}（期间管理）——补账会写历史期间，属财务主管动作。
     */
    @PostMapping("/backfill")
    @PreAuthorize("hasAuthority('fin:period')")
    public Result<BackfillResult> backfill() {
        return Result.ok(backfillService.backfill());
    }
}
