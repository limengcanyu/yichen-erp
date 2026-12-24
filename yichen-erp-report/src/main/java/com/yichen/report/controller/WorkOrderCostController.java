package com.yichen.report.controller;

import com.yichen.common.Result;
import com.yichen.report.dto.WorkOrderBatch;
import com.yichen.report.dto.WorkOrderCostResponse;
import com.yichen.report.service.WorkOrderCostService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 生产成本报表（M59-A）：工单成本表。
 *
 * <p>权限沿用 {@code report:analysis}（与账龄/存货成本同一个岗位，零新权限码，坑 49）。
 */
@RestController
@RequestMapping("/api/v1/reports/production")
@RequiredArgsConstructor
public class WorkOrderCostController {

    private final WorkOrderCostService service;

    /**
     * 工单成本表：按工单聚合完工入库的材料 / 人工 / 制造费用 + 重估调整。
     *
     * @param period       期间 yyyy-MM，空表示不限
     * @param keyword      工单号 / 物料编码 / 物料名称
     * @param onlyAbnormal 只看「有完工数量但料工费全 0」的工单
     */
    @GetMapping("/work-order-cost")
    @PreAuthorize("hasAuthority('report:analysis')")
    public Result<WorkOrderCostResponse> list(
            @RequestParam(required = false) String period,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "false") boolean onlyAbnormal,
            @RequestParam(defaultValue = "1") int pageNum,
            @RequestParam(defaultValue = "20") int pageSize) {
        return Result.ok(service.page(period, keyword, onlyAbnormal, pageNum, pageSize));
    }

    /** 某工单的分批入库明细（行展开） */
    @GetMapping("/work-order-cost/{workOrderNo}/batches")
    @PreAuthorize("hasAuthority('report:analysis')")
    public Result<List<WorkOrderBatch>> batches(@PathVariable String workOrderNo) {
        return Result.ok(service.batches(workOrderNo));
    }
}
