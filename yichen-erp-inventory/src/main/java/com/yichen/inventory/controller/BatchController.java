package com.yichen.inventory.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.inventory.dto.BatchTraceView;
import com.yichen.inventory.dto.BatchView;
import com.yichen.inventory.service.BatchQueryService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

/**
 * 批次档案查询与追溯（M16-C）
 *
 * <p>带结存与效期筛选的列表放这里而不是 base：结存量属于库存，base 反向依赖 inventory 会成环。
 * 档案本身的增删改在 /api/v1/base/batches。
 */
@RestController
@RequestMapping("/api/v1/inventory/batches")
@RequiredArgsConstructor
public class BatchController {

    private final BatchQueryService batchQueryService;

    /**
     * 批次档案台账：档案属性 + 跨仓结存 + 效期状态
     *
     * @param expiryStatus EXPIRED 已过期 / NEAR_EXPIRY 30 天内到期 / NORMAL 正常
     */
    @GetMapping
    @PreAuthorize("hasAuthority('base:batch')")
    public Result<IPage<BatchView>> page(@RequestParam(defaultValue = "1") long pageNum,
                                         @RequestParam(defaultValue = "20") long pageSize,
                                         @RequestParam(required = false) String keyword,
                                         @RequestParam(required = false) Long materialId,
                                         @RequestParam(required = false) String expiryStatus,
                                         @RequestParam(required = false) String status) {
        return Result.ok(batchQueryService.page(pageNum, pageSize, keyword, materialId, expiryStatus, status));
    }

    /** 批次追溯：入库来源 + 出库去向（流水自带 bizNo，前端按 bizType 跳单据） */
    @GetMapping("/{id}/trace")
    @PreAuthorize("hasAuthority('base:batch')")
    public Result<BatchTraceView> trace(@PathVariable Long id) {
        return Result.ok(batchQueryService.trace(id));
    }
}
