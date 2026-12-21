package com.yichen.finance.controller;

import com.yichen.common.Result;
import com.yichen.finance.dto.BackfillResult;
import com.yichen.finance.service.StockAdjustBackfillService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 盘点 / 库存修正的记账维护接口（M42）。
 *
 * <p>只做一件事：把 M42 上线前发生、当时没有记账的盘点差异与手工修正流水补上凭证。
 * 日常记账是盘点审核、手工修正时同事务完成的，不经过这里。
 */
@RestController
@RequestMapping("/api/v1/finance/stock-adjust")
@RequiredArgsConstructor
public class StockAdjustVoucherController {

    private final StockAdjustBackfillService backfillService;

    /**
     * 历史盘点 / 库存修正流水补账。
     *
     * <p>幂等：可重复调用，已记账的记录只会被计进 {@code existed}。
     * 落在已关账期间的记录计进 {@code skippedPeriodClosed}，不自动反关账。
     * 权限复用 {@code fin:period}（期间管理）——补账会写历史期间，属财务主管动作。
     */
    @PostMapping("/backfill")
    @PreAuthorize("hasAuthority('fin:period')")
    public Result<BackfillResult> backfill() {
        return Result.ok(backfillService.backfill());
    }
}
