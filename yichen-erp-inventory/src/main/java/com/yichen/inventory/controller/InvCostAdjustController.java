package com.yichen.inventory.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.common.Result;
import com.yichen.inventory.entity.InvCostAdjust;
import com.yichen.inventory.mapper.InvCostAdjustMapper;
import com.yichen.inventory.service.InvCostAdjustService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;

/**
 * 产成品成本重估单查询（M22-B）。
 *
 * <p>重估由 MES 自动触发（成本补齐后调开放平台），管理端只读：这里没有「新建/审核」接口，
 * 因为重估的输入是「工单实际材料成本」，人工编一个金额进来没有业务意义。
 */
@RestController
@RequestMapping("/api/v1/inventory/cost-adjusts")
@RequiredArgsConstructor
public class InvCostAdjustController {

    private final InvCostAdjustMapper adjustMapper;
    private final InvCostAdjustService adjustService;

    /** 列表：按工单号 / 单号 / 状态筛选 */
    @GetMapping
    @PreAuthorize("hasAuthority('inv:stock')")
    public Result<IPage<InvCostAdjust>> list(@RequestParam(defaultValue = "1") long pageNum,
                                             @RequestParam(defaultValue = "20") long pageSize,
                                             @RequestParam(required = false) String workOrderNo,
                                             @RequestParam(required = false) String docNo,
                                             @RequestParam(required = false) String status) {
        LambdaQueryWrapper<InvCostAdjust> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(workOrderNo)) wrapper.like(InvCostAdjust::getWorkOrderNo, workOrderNo.trim());
        if (StringUtils.hasText(docNo)) wrapper.like(InvCostAdjust::getDocNo, docNo.trim());
        if (StringUtils.hasText(status)) wrapper.eq(InvCostAdjust::getStatus, status.trim());
        wrapper.orderByDesc(InvCostAdjust::getCreatedTime);
        return Result.ok(adjustMapper.selectPage(new Page<>(pageNum, pageSize), wrapper));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('inv:stock')")
    public Result<InvCostAdjust> detail(@PathVariable Long id) {
        return Result.ok(adjustService.get(id));
    }
}
