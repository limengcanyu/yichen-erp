package com.yichen.base.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.base.entity.BaseBatch;
import com.yichen.base.mapper.BaseBatchMapper;
import com.yichen.base.service.BatchService;
import com.yichen.common.Result;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 批次档案（纯档案维护；带结存与效期筛选的列表在 inventory 的 /api/v1/inventory/batches，
 * 因为结存量属于 inventory，base 不能反向依赖它）
 */
@RestController
@RequestMapping("/api/v1/base/batches")
@RequiredArgsConstructor
public class BaseBatchController {

    private final BaseBatchMapper batchMapper;
    private final BatchService batchService;

    @GetMapping
    @PreAuthorize("hasAuthority('base:batch')")
    public Result<IPage<BaseBatch>> list(@RequestParam(defaultValue = "1") long pageNum,
                                         @RequestParam(defaultValue = "20") long pageSize,
                                         @RequestParam(required = false) String keyword,
                                         @RequestParam(required = false) Long materialId,
                                         @RequestParam(required = false) String status) {
        LambdaQueryWrapper<BaseBatch> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            wrapper.and(w -> w.like(BaseBatch::getBatchNo, keyword)
                    .or().like(BaseBatch::getSupplierBatchNo, keyword)
                    .or().like(BaseBatch::getSourceDocNo, keyword));
        }
        if (materialId != null) {
            wrapper.eq(BaseBatch::getMaterialId, materialId);
        }
        if (StringUtils.hasText(status)) {
            wrapper.eq(BaseBatch::getStatus, status);
        }
        wrapper.orderByDesc(BaseBatch::getCreatedTime);
        return Result.ok(batchMapper.selectPage(new Page<>(pageNum, pageSize), wrapper));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('base:batch')")
    public Result<BaseBatch> detail(@PathVariable Long id) {
        return Result.ok(batchService.getById(id));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('base:batch:edit')")
    public Result<BaseBatch> create(@RequestBody BaseBatch batch) {
        return Result.ok(batchService.create(batch));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('base:batch:edit')")
    public Result<BaseBatch> update(@PathVariable Long id, @RequestBody BaseBatch batch) {
        return Result.ok(batchService.update(id, batch));
    }

    /** 冻结 / 解冻。冻结后指定该批次出库会被拒绝 */
    @PostMapping("/{id}/status")
    @PreAuthorize("hasAuthority('base:batch:edit')")
    public Result<BaseBatch> changeStatus(@PathVariable Long id, @RequestBody Map<String, String> body) {
        return Result.ok(batchService.changeStatus(id, body.get("status")));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('base:batch:delete')")
    public Result<Void> delete(@PathVariable Long id) {
        batchService.delete(id);
        return Result.ok();
    }
}
