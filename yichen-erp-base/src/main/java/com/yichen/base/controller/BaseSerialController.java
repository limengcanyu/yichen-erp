package com.yichen.base.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.base.entity.BaseSerial;
import com.yichen.base.service.SerialService;
import com.yichen.common.Result;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 序列号档案（M65）
 *
 * <p>只有档案 CRUD 与「单据行选择器」。位置/在库/卖给谁等派生事实由 inv_stock + inv_transaction 得出：
 * 列表里的在库数量是回填的，追溯链在 report 模块（`/api/v1/reports/serial/trace`）。
 */
@RestController
@RequestMapping("/api/v1/base/serials")
@RequiredArgsConstructor
public class BaseSerialController {

    private final SerialService serialService;

    @GetMapping
    @PreAuthorize("hasAuthority('base:serial')")
    public Result<IPage<BaseSerial>> list(@RequestParam(defaultValue = "1") long pageNum,
                                          @RequestParam(defaultValue = "20") long pageSize,
                                          @RequestParam(required = false) Long materialId,
                                          @RequestParam(required = false) String keyword,
                                          @RequestParam(required = false) Boolean inStock) {
        return Result.ok(serialService.page(pageNum, pageSize, materialId, keyword, inStock));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('base:serial')")
    public Result<BaseSerial> detail(@PathVariable Long id) {
        return Result.ok(serialService.detail(id));
    }

    /**
     * 单据行选择器：某物料在某仓还有量的序列号清单。
     * 给采购退货 / 销售出库 / 调拨等页面用；权限只要求「能看序列号档案」。
     */
    @GetMapping("/options")
    @PreAuthorize("hasAuthority('base:serial')")
    public Result<List<String>> options(@RequestParam Long materialId,
                                        @RequestParam(required = false) Long warehouseId) {
        return Result.ok(serialService.options(materialId, warehouseId));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('base:serial:edit')")
    public Result<BaseSerial> create(@RequestBody BaseSerial serial) {
        return Result.ok(serialService.create(serial));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('base:serial:edit')")
    public Result<BaseSerial> update(@PathVariable Long id, @RequestBody BaseSerial serial) {
        return Result.ok(serialService.update(id, serial));
    }

    /** 冻结 / 解冻（人为决定，与库存状态无关）：必须说明原因（M68，见 SerialService#changeStatus） */
    @PostMapping("/{id}/status")
    @PreAuthorize("hasAuthority('base:serial:edit')")
    public Result<BaseSerial> changeStatus(@PathVariable Long id,
                                           @RequestBody(required = false) SerialStatusRequest request) {
        if (request == null || request.status() == null) {
            throw new com.yichen.common.BusinessException(com.yichen.common.ErrorCode.PARAM_ERROR,
                    "请传 {\"status\":\"FROZEN|ACTIVE\",\"reason\":\"...\"}（M68 起冻结必须填原因）");
        }
        return Result.ok(serialService.changeStatus(id, request.status(), request.reason()));
    }

    /** 冻结/解冻请求体（M68） */
    public record SerialStatusRequest(String status, String reason) {
    }

    /** 检验结论判定（M69）：FAILED 会自动冻结，说明进冻结原因 */
    @PostMapping("/{id}/inspection")
    @PreAuthorize("hasAuthority('base:serial:edit')")
    public Result<BaseSerial> judgeInspection(@PathVariable Long id,
                                              @RequestBody(required = false) SerialInspectionRequest request) {
        if (request == null || request.status() == null) {
            throw new com.yichen.common.BusinessException(com.yichen.common.ErrorCode.PARAM_ERROR,
                    "请传 {\"status\":\"NONE|PENDING|PASSED|FAILED\",\"note\":\"...\"}");
        }
        return Result.ok(serialService.judgeInspection(id, request.status(), request.note()));
    }

    /** 检验结论请求体（M69） */
    public record SerialInspectionRequest(String status, String note) {
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('base:serial:delete')")
    public Result<Void> delete(@PathVariable Long id) {
        serialService.delete(id);
        return Result.ok();
    }
}
