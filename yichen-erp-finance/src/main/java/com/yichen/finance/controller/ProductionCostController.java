package com.yichen.finance.controller;

import com.yichen.common.Result;
import com.yichen.finance.dto.BackfillResult;
import com.yichen.finance.dto.ProductionSplitFixView;
import com.yichen.finance.service.ProductionBackfillService;
import com.yichen.finance.service.ProductionSplitFixService;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 生产存货成本维护接口（M41 / M86）。
 *
 * <p>两件事：
 * <ol>
 *   <li>M41 的补账：把上线前发生、当时没有记账的 MES 完工/领料流水补上凭证；</li>
 *   <li>M86 的订正：把历史完工积在 5001 的贷方余额一次性重分类到 5002（可反做）。</li>
 * </ol>
 * 日常的完工/领料记账是 MES 推送时同事务完成的，不经过这里。
 */
@RestController
@RequestMapping("/api/v1/finance/production")
@RequiredArgsConstructor
public class ProductionCostController {

    private final ProductionBackfillService backfillService;
    private final ProductionSplitFixService splitFixService;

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

    /**
     * 生产成本口径订正（M86）：把期间末 5001 的贷方余额重分类到 5002。
     *
     * <p>权限复用 {@code fin:period:closing}（与结转损益/反结转同一个码）：订正属期末调整动作，
     * 新开权限码要同时改权限种子、路由与手写侧栏菜单三处（坑 48/49），语义上也没有必要。
     * 重复调用 = 按当前余额重算（返回 {@code alreadyFixed=true}）。
     */
    @PostMapping("/receipt-split-fix")
    @PreAuthorize("hasAuthority('fin:period:closing')")
    public Result<ProductionSplitFixView> fixReceiptSplit(@RequestBody SplitFixRequest request) {
        return Result.ok(splitFixService.fix(request == null ? null : request.getPeriod()));
    }

    /** 撤销订正（逻辑删除凭证，不置 VOID） */
    @PostMapping("/receipt-split-fix/rollback")
    @PreAuthorize("hasAuthority('fin:period:closing')")
    public Result<ProductionSplitFixView> rollbackReceiptSplit(@RequestBody SplitFixRequest request) {
        return Result.ok(splitFixService.rollback(request == null ? null : request.getPeriod()));
    }

    /** 入参：{@code { "period": "yyyy-MM" }} */
    @Data
    public static class SplitFixRequest {
        private String period;
    }
}
