package com.yichen.base.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.Result;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;

/**
 * 物料管理
 */
@RestController
@RequestMapping("/api/v1/base/materials")
@RequiredArgsConstructor
public class BaseMaterialController {

    private final BaseMaterialMapper materialMapper;

    @GetMapping
    public Result<IPage<BaseMaterial>> list(@RequestParam(defaultValue = "1") long pageNum,
                                            @RequestParam(defaultValue = "20") long pageSize,
                                            @RequestParam(required = false) String keyword,
                                            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime updatedTimeAfter) {
        LambdaQueryWrapper<BaseMaterial> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            wrapper.and(w -> w.like(BaseMaterial::getCode, keyword)
                    .or().like(BaseMaterial::getName, keyword)
                    .or().like(BaseMaterial::getSpec, keyword));
        }
        // 增量同步：只取该时间之后有变更的数据，按更新时间升序返回
        if (updatedTimeAfter != null) {
            wrapper.ge(BaseMaterial::getUpdatedTime, updatedTimeAfter).orderByAsc(BaseMaterial::getUpdatedTime);
        } else {
            wrapper.orderByDesc(BaseMaterial::getCreatedTime);
        }
        return Result.ok(materialMapper.selectPage(new Page<>(pageNum, pageSize), wrapper));
    }

    @PostMapping
    public Result<BaseMaterial> create(@RequestBody BaseMaterial material) {
        validate(material);
        material.setId(null);
        material.setStatus("ENABLED");
        materialMapper.insert(material);
        return Result.ok(material);
    }

    @PutMapping("/{id}")
    public Result<Void> update(@PathVariable Long id, @RequestBody BaseMaterial material) {
        material.setId(id);
        material.setCode(null); // 编码不允许修改
        materialMapper.updateById(material);
        return Result.ok();
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        materialMapper.deleteById(id);
        return Result.ok();
    }

    private void validate(BaseMaterial material) {
        if (!StringUtils.hasText(material.getCode())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "物料编码不能为空");
        }
        if (!StringUtils.hasText(material.getName())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "物料名称不能为空");
        }
        Long count = materialMapper.selectCount(new LambdaQueryWrapper<BaseMaterial>()
                .eq(BaseMaterial::getCode, material.getCode()));
        if (count > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "物料编码已存在");
        }
    }
}
