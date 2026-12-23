package com.yichen.report.controller;

import com.yichen.common.Result;
import com.yichen.report.dto.CostLedgerResponse;
import com.yichen.report.dto.TransScopeResponse;
import com.yichen.report.dto.ValuationResponse;
import com.yichen.report.dto.VoucherGapResponse;
import com.yichen.report.service.InventoryCostService;
import com.yichen.report.service.TransScopeService;
import com.yichen.report.service.VoucherGapService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;

/**
 * 存货成本报表（M40）：成本明细账与结存估值。
 *
 * <p>权限复用 {@code report:analysis}（与账龄/价格趋势/周转同一个岗位，不新增权限码）。
 */
@RestController
@RequestMapping("/api/v1/reports/inventory")
@RequiredArgsConstructor
public class InventoryCostController {

    private final InventoryCostService inventoryCostService;
    private final TransScopeService transScopeService;
    private final VoucherGapService voucherGapService;

    /**
     * 成本明细账：单物料的数量金额式账页，含期初、逐笔结存、期末与台账对账。
     */
    @GetMapping("/cost-ledger")
    @PreAuthorize("hasAuthority('report:analysis')")
    public Result<CostLedgerResponse> costLedger(
            @RequestParam Long materialId,
            @RequestParam(required = false) Long warehouseId,
            @RequestParam(required = false) String batchNo,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return Result.ok(inventoryCostService.costLedger(materialId, warehouseId, batchNo, from, to));
    }

    /**
     * 结存估值表：截至 asOf 的物料 × 仓库 × 批次结存，含与存货科目 1405 的对账。
     */
    @GetMapping("/valuation")
    @PreAuthorize("hasAuthority('report:analysis')")
    public Result<ValuationResponse> valuation(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf,
            @RequestParam(required = false) Long warehouseId,
            @RequestParam(required = false) Long materialId) {
        return Result.ok(inventoryCostService.valuation(asOf, warehouseId, materialId));
    }

    /**
     * 记账范围自检（M56）：区间内每种库存流水类型该不该记总账，以及有没有「没登记口径」的新类型。
     *
     * <p>流量口径（{@code [from, to)}），与估值表的时点口径参数不同，刻意不复用同一个字段。
     */
    @GetMapping("/trans-scope")
    @PreAuthorize("hasAuthority('report:analysis')")
    public Result<TransScopeResponse> transScope(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) Long warehouseId) {
        return Result.ok(transScopeService.scope(from, to, warehouseId));
    }

    /**
     * 单据级缺口对账（M57）：把「存货科目余额与账面不平」落到具体单据——
     * 哪张单没出凭证、哪张凭证作废了库存没回滚、哪张金额对不上、哪张凭证没有对应流水。
     *
     * <p>只读，不补账；{@code asOf} 时点口径，与估值表同一个截止日。
     * 按族过滤时不与估值差异比对（缺口只覆盖一个族，本来就不该相等）。
     */
    @GetMapping("/voucher-gap")
    @PreAuthorize("hasAuthority('report:analysis')")
    public Result<VoucherGapResponse> voucherGap(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf,
            @RequestParam(required = false) String family,
            @RequestParam(required = false) Integer limit) {
        return Result.ok(voucherGapService.reconcile(asOf, family, limit));
    }
}
