package com.yichen.report.controller;

import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.Result;
import com.yichen.finance.dto.AgingDetailRow;
import com.yichen.finance.dto.AgingSalesmanSummary;
import com.yichen.finance.dto.AgingSummary;
import com.yichen.common.excel.ExcelExporter;
import com.yichen.common.excel.ExcelResponse;
import com.yichen.finance.export.ReportExportAssembler;
import com.yichen.report.dto.PriceTrendResponse;
import com.yichen.report.dto.TurnoverResponse;
import com.yichen.report.dto.WarehouseTrendResponse;
import com.yichen.report.service.AnalysisService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 经营分析报表
 *
 * <p>账龄表（M50）由财务模块的 {@code AgingService} 实现，本控制器只做入口与权限。
 * 为什么不放在 {@code /finance/aging}：账龄页一直挂在「经营分析」菜单下、权限是
 * {@code report:analysis}，换路径就得同时改路由、菜单、权限三处（坑 49），而收益为零。
 * <b>一套口径、一个端点、一个页面</b>比「财务报表都归财务模块」的形式更重要。
 */
@RestController
@RequestMapping("/api/v1/reports")
@RequiredArgsConstructor
public class AnalysisController {

    private final AnalysisService analysisService;

    /**
     * 应收应付账龄汇总。
     *
     * <p>口径见 docs/ar-ap-aging-design.md。{@code total} 是「当前筛选结果的合计」，
     * 被 keyword / minOutstanding / onlyOverdue 过滤掉的行不计入。
     */
    @GetMapping("/aging")
    @PreAuthorize("hasAuthority('report:analysis')")
    public Result<AgingSummary> aging(
            @RequestParam(required = false) String type,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf,
            @RequestParam(required = false) String basis,
            @RequestParam(required = false) Long partnerId,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) BigDecimal minOutstanding,
            @RequestParam(required = false) Boolean onlyOverdue) {
        return Result.ok(analysisService.aging(type, asOf, basis, partnerId, keyword, minOutstanding, onlyOverdue));
    }

    /**
     * 账龄表导出（M92）。筛选条件与查询完全相同，合计同样是「当前筛选结果的合计」（坑 64）。
     */
    @GetMapping("/aging/export")
    @PreAuthorize("hasAuthority('report:analysis')")
    public ResponseEntity<byte[]> exportAging(
            @RequestParam(required = false) String type,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf,
            @RequestParam(required = false) String basis,
            @RequestParam(required = false) Long partnerId,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) BigDecimal minOutstanding,
            @RequestParam(required = false) Boolean onlyOverdue) {
        AgingSummary summary = analysisService.aging(type, asOf, basis, partnerId, keyword, minOutstanding, onlyOverdue);
        byte[] bytes = ExcelExporter.write(ReportExportAssembler.aging(summary));
        // 文件名给中文：用户在下载列表里看到的是「应收账龄_2026-12-26.xlsx」，不是类型码
        String typeName = "PAYABLE".equalsIgnoreCase(summary.getType()) ? "应付账龄" : "应收账龄";
        return ExcelResponse.of(bytes, ExcelResponse.filename(typeName, String.valueOf(summary.getAsOf())));
    }

    /**
     * 按业务员的应收账龄（M84）。
     *
     * <p>{@code type} 故意**不接收**：应付侧没有「采购员」主数据，传 {@code PAYABLE}
     * 只会得到一列全「未分派」，不如直接拒绝（前端按业务员分组时也把应付按钮置灰）。
     *
     * <p>与 {@code /aging} 的关系：同一份未结金额算法、不同的聚合键。
     * {@code Σ(按业务员 rows.outstanding)} 必须与同 asOf/basis 下 {@code /aging?type=RECEIVABLE}
     * 的合计逐分相等——两边对不上说明取数口分叉了。
     */
    @GetMapping("/aging/by-salesman")
    @PreAuthorize("hasAuthority('report:analysis')")
    public Result<AgingSalesmanSummary> agingBySalesman(
            @RequestParam(required = false) String type,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf,
            @RequestParam(required = false) String basis,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) BigDecimal minOutstanding,
            @RequestParam(required = false) Boolean onlyOverdue) {
        // 显式收 type 再校验，而不是干脆不接：调用方把 PAYABLE 传进来时，
        // 静默返回一遍应收数据是最糟的结果——用户会把它当成应付账龄看
        if (type != null && !type.isBlank() && !"RECEIVABLE".equalsIgnoreCase(type.trim())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "应付账龄暂不支持按业务员分组");
        }
        return Result.ok(analysisService.agingBySalesman(asOf, basis, keyword, minOutstanding, onlyOverdue));
    }

    /** 账龄明细：某个往来单位在截止日的未结单据（点汇总行展开）。 */
    @GetMapping("/aging/detail")
    @PreAuthorize("hasAuthority('report:analysis')")
    public Result<List<AgingDetailRow>> agingDetail(
            @RequestParam(required = false) String type,
            @RequestParam Long partnerId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf,
            @RequestParam(required = false) String basis) {
        return Result.ok(analysisService.agingDetail(type, partnerId, asOf, basis));
    }

    @GetMapping("/purchase-price")
    @PreAuthorize("hasAuthority('report:analysis')")
    public Result<PriceTrendResponse> purchasePrice(
            @RequestParam Long materialId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return Result.ok(analysisService.purchasePrice(materialId, from, to));
    }

    @GetMapping("/inventory-turnover")
    @PreAuthorize("hasAuthority('report:analysis')")
    public Result<TurnoverResponse> turnover(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return Result.ok(analysisService.turnover(from, to));
    }

    /** 按仓库存趋势（M113）：每仓每日期末结存、区间平均库存、销货成本与周转天数。 */
    @GetMapping("/stock/warehouse-trend")
    @PreAuthorize("hasAuthority('report:analysis')")
    public Result<WarehouseTrendResponse> warehouseTrend(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) List<Long> warehouseIds) {
        return Result.ok(analysisService.warehouseTrend(from, to, warehouseIds));
    }
}
