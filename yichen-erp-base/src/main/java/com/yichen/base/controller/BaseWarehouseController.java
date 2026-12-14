package com.yichen.base.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.Result;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;

/**
 * 仓库管理（含增量同步参数，供 MES 对接）
 */
@RestController
@RequestMapping("/api/v1/base/warehouses")
@RequiredArgsConstructor
public class BaseWarehouseController {

    private final BaseWarehouseMapper warehouseMapper;

    @GetMapping
    @PreAuthorize("hasAnyAuthority('inv:warehouse', 'inv:stock')")
    public Result<IPage<BaseWarehouse>> list(@RequestParam(defaultValue = "1") long pageNum,
                                             @RequestParam(defaultValue = "20") long pageSize,
                                             @RequestParam(required = false) String keyword,
                                             @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime updatedTimeAfter) {
        LambdaQueryWrapper<BaseWarehouse> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            wrapper.and(w -> w.like(BaseWarehouse::getCode, keyword)
                    .or().like(BaseWarehouse::getName, keyword));
        }
        if (updatedTimeAfter != null) {
            wrapper.ge(BaseWarehouse::getUpdatedTime, updatedTimeAfter).orderByAsc(BaseWarehouse::getUpdatedTime);
        } else {
            wrapper.orderByDesc(BaseWarehouse::getCreatedTime);
        }
        return Result.ok(warehouseMapper.selectPage(new Page<>(pageNum, pageSize), wrapper));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('inv:warehouse')")
    public Result<BaseWarehouse> create(@RequestBody BaseWarehouse warehouse) {
        if (!StringUtils.hasText(warehouse.getCode()) || !StringUtils.hasText(warehouse.getName())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "仓库编码和名称不能为空");
        }
        Long count = warehouseMapper.selectCount(new LambdaQueryWrapper<BaseWarehouse>()
                .eq(BaseWarehouse::getCode, warehouse.getCode()));
        if (count > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "仓库编码已存在");
        }
        warehouse.setId(null);
        warehouse.setStatus("ENABLED");
        warehouseMapper.insert(warehouse);
        return Result.ok(warehouse);
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('inv:warehouse')")
    public Result<Void> update(@PathVariable Long id, @RequestBody BaseWarehouse warehouse) {
        warehouse.setId(id);
        warehouse.setCode(null);
        warehouseMapper.updateById(warehouse);
        return Result.ok();
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('inv:warehouse')")
    public Result<Void> delete(@PathVariable Long id) {
        warehouseMapper.deleteById(id);
        return Result.ok();
    }
}
