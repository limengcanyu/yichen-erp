package com.yichen.report.controller;

import com.yichen.common.Result;
import com.yichen.report.dto.CostLedgerResponse;
import com.yichen.report.dto.ValuationResponse;
import com.yichen.report.service.InventoryCostService;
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
}
