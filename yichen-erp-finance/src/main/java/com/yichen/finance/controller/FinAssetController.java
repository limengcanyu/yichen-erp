package com.yichen.finance.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.finance.dto.AssetDetailView;
import com.yichen.finance.dto.AssetRequest;
import com.yichen.finance.dto.AssetSummaryView;
import com.yichen.finance.dto.DepreciationRollbackResult;
import com.yichen.finance.dto.DepreciationRunResult;
import com.yichen.finance.entity.FinAsset;
import com.yichen.finance.entity.FinAssetDepreciation;
import com.yichen.finance.service.FixedAssetService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;

/**
 * 固定资产：卡片维护 / 启用 / 月度计提折旧 / 反计提 / 报废处置 / 台账汇总（M39）。
 * <p>路由说明：{@code /assets/depreciation} 与 {@code /assets/summary} 是字面量段，
 * Spring MVC 的模式比较会优先匹配字面量而不是 {@code /assets/{id}}，不会把 "depreciation" 当成 id。
 */
@RestController
@RequestMapping("/api/v1/finance/assets")
@RequiredArgsConstructor
public class FinAssetController {

    private final FixedAssetService assetService;

    @GetMapping
    @PreAuthorize("hasAuthority('fin:asset')")
    public Result<IPage<FinAsset>> page(@RequestParam(defaultValue = "1") long pageNum,
                                        @RequestParam(defaultValue = "20") long pageSize,
                                        @RequestParam(required = false) String keyword,
                                        @RequestParam(required = false) String assetCategory,
                                        @RequestParam(required = false) String status,
                                        @RequestParam(required = false) Long deptId) {
        return Result.ok(assetService.page(pageNum, pageSize, keyword, assetCategory, status, deptId));
    }

    @GetMapping("/summary")
    @PreAuthorize("hasAuthority('fin:asset')")
    public Result<AssetSummaryView> summary() {
        return Result.ok(assetService.summary());
    }

    @GetMapping("/depreciation")
    @PreAuthorize("hasAuthority('fin:asset')")
    public Result<List<FinAssetDepreciation>> listDepreciation(@RequestParam String period) {
        return Result.ok(assetService.listDepreciation(period));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('fin:asset')")
    public Result<AssetDetailView> detail(@PathVariable Long id) {
        return Result.ok(assetService.detail(id));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('fin:asset:write')")
    public Result<FinAsset> create(@RequestBody AssetRequest req) {
        return Result.ok(assetService.create(req));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('fin:asset:write')")
    public Result<FinAsset> update(@PathVariable Long id, @RequestBody AssetRequest req) {
        return Result.ok(assetService.update(id, req));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('fin:asset:write')")
    public Result<Void> delete(@PathVariable Long id) {
        assetService.delete(id);
        return Result.ok(null);
    }

    @PostMapping("/{id}/activate")
    @PreAuthorize("hasAuthority('fin:asset:write')")
    public Result<FinAsset> activate(@PathVariable Long id,
                                     @RequestBody(required = false) AssetRequest req) {
        return Result.ok(assetService.activate(id, req));
    }

    @PostMapping("/depreciation")
    @PreAuthorize("hasAuthority('fin:asset:depreciate')")
    public Result<DepreciationRunResult> runDepreciation(@RequestParam String period) {
        return Result.ok(assetService.runDepreciation(period));
    }

    @PostMapping("/depreciation/rollback")
    @PreAuthorize("hasAuthority('fin:asset:depreciate')")
    public Result<DepreciationRollbackResult> rollbackDepreciation(@RequestParam String period) {
        return Result.ok(assetService.rollbackDepreciation(period));
    }

    @PostMapping("/{id}/dispose")
    @PreAuthorize("hasAuthority('fin:asset:dispose')")
    public Result<FinAsset> dispose(@PathVariable Long id,
                                    @RequestParam(required = false)
                                    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate disposalDate) {
        return Result.ok(assetService.dispose(id, disposalDate));
    }
}
