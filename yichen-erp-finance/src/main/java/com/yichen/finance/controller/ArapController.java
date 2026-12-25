package com.yichen.finance.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.finance.dto.AssignSalesmanRequest;
import com.yichen.finance.dto.BackfillResult;
import com.yichen.finance.dto.ProfitStatementView;
import com.yichen.finance.dto.SettleRequest;
import com.yichen.finance.entity.FinPayable;
import com.yichen.finance.entity.FinReceivable;
import com.yichen.finance.entity.FinSettlement;
import com.yichen.finance.service.ArapService;
import com.yichen.finance.service.ProfitStatementService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;

/**
 * 应收应付与核销、经营利润报表
 */
@RestController
@RequestMapping("/api/v1/finance")
@RequiredArgsConstructor
public class ArapController {

    private final ArapService arapService;
    private final ProfitStatementService profitStatementService;

    @GetMapping("/receivables")
    @PreAuthorize("hasAuthority('fin:receivable')")
    public Result<IPage<FinReceivable>> receivables(@RequestParam(defaultValue = "1") long pageNum,
                                                    @RequestParam(defaultValue = "20") long pageSize,
                                                    @RequestParam(required = false) Long customerId,
                                                    @RequestParam(required = false) String status,
                                                    @RequestParam(required = false) String keyword) {
        return Result.ok(arapService.receivables(pageNum, pageSize, customerId, status, keyword));
    }

    /**
     * 补录未分派应收的业务员（M84 D15）。
     *
     * <p><b>只给接口，不给页面入口</b>：V80 之前的历史应收全是未分派，需要一次性归位，
     * 但这是数据治理动作、不是日常业务，页面入口留到有真实需求再加。
     * 权限复用应收台账的 {@code fin:receivable}，不新增权限码 / 菜单（坑 49）。
     *
     * <p>语义是「把没人认领的账挂到人头上」，不是「换人」——已归属的会以 30002 拒绝。
     */
    @PutMapping("/receivables/{id}/salesman")
    @PreAuthorize("hasAuthority('fin:receivable')")
    public Result<Void> assignSalesman(@PathVariable Long id, @RequestBody AssignSalesmanRequest req) {
        arapService.assignSalesman(id, req.getSalesmanId());
        return Result.ok();
    }

    @GetMapping("/payables")
    @PreAuthorize("hasAuthority('fin:payable')")
    public Result<IPage<FinPayable>> payables(@RequestParam(defaultValue = "1") long pageNum,
                                              @RequestParam(defaultValue = "20") long pageSize,
                                              @RequestParam(required = false) Long supplierId,
                                              @RequestParam(required = false) String status,
                                              @RequestParam(required = false) String keyword) {
        return Result.ok(arapService.payables(pageNum, pageSize, supplierId, status, keyword));
    }

    @PostMapping("/receivables/{id}/settle")
    @PreAuthorize("hasAuthority('fin:settle')")
    public Result<Void> settleReceivable(@PathVariable Long id, @RequestBody SettleRequest req) {
        arapService.settle("RECEIVE", id, req);
        return Result.ok();
    }

    @PostMapping("/payables/{id}/settle")
    @PreAuthorize("hasAuthority('fin:settle')")
    public Result<Void> settlePayable(@PathVariable Long id, @RequestBody SettleRequest req) {
        arapService.settle("PAY", id, req);
        return Result.ok();
    }

    @GetMapping("/settlements")
    @PreAuthorize("hasAnyAuthority('fin:receivable', 'fin:payable')")
    public Result<List<FinSettlement>> settlements(@RequestParam(required = false) String settleType,
                                                   @RequestParam(required = false) Long targetId) {
        return Result.ok(arapService.settlements(settleType, targetId));
    }

    /**
     * 作废一笔核销：出红字冲销凭证 + 回退应收/应付已核销金额 + 核销记录置 REVERSED。
     * <p>语义与口径见 docs/settlement-reversal-design.md：原核销凭证保持 POSTED 不动，另出反向凭证。
     */
    @PostMapping("/settlements/{id}/reverse")
    @PreAuthorize("hasAuthority('fin:settle')")
    public Result<Void> reverseSettlement(@PathVariable Long id) {
        arapService.reverseSettlement(id);
        return Result.ok();
    }

    /**
     * 历史核销补账：把「有核销流水、没有凭证」的老数据补上。
     * 幂等可重复调用；已关账期间会跳过并计数，需先反关账再重跑。
     */
    @PostMapping("/settlements/backfill")
    @PreAuthorize("hasAuthority('fin:settle')")
    public Result<BackfillResult> backfillSettlements() {
        return Result.ok(arapService.backfillSettlementVouchers());
    }

    /**
     * 利润表（损益表）：本期 + 本年累计两列，三层小计。路径与权限沿用旧的经营利润报表（M51 升级，不新开端点）。
     * 口径见 docs/profit-statement-design.md §6。
     */
    @GetMapping("/reports/profit")
    @PreAuthorize("hasAuthority('fin:report')")
    public Result<ProfitStatementView> profitStatement(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return Result.ok(profitStatementService.build(from, to));
    }
}
