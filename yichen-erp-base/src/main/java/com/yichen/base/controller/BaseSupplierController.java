package com.yichen.base.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.Result;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;

/**
 * 供应商管理
 */
@RestController
@RequestMapping("/api/v1/base/suppliers")
@RequiredArgsConstructor
public class BaseSupplierController {

    private final BaseSupplierMapper supplierMapper;

    @GetMapping
    public Result<IPage<BaseSupplier>> list(@RequestParam(defaultValue = "1") long pageNum,
                                            @RequestParam(defaultValue = "20") long pageSize,
                                            @RequestParam(required = false) String keyword,
                                            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime updatedTimeAfter) {
        LambdaQueryWrapper<BaseSupplier> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            wrapper.and(w -> w.like(BaseSupplier::getCode, keyword)
                    .or().like(BaseSupplier::getName, keyword)
                    .or().like(BaseSupplier::getContact, keyword)
                    .or().like(BaseSupplier::getPhone, keyword));
        }
        if (updatedTimeAfter != null) {
            wrapper.ge(BaseSupplier::getUpdatedTime, updatedTimeAfter).orderByAsc(BaseSupplier::getUpdatedTime);
        } else {
            wrapper.orderByDesc(BaseSupplier::getCreatedTime);
        }
        return Result.ok(supplierMapper.selectPage(new Page<>(pageNum, pageSize), wrapper));
    }

    @PostMapping
    public Result<BaseSupplier> create(@RequestBody BaseSupplier supplier) {
        validate(supplier);
        supplier.setId(null);
        supplier.setStatus("ENABLED");
        supplierMapper.insert(supplier);
        return Result.ok(supplier);
    }

    @PutMapping("/{id}")
    public Result<Void> update(@PathVariable Long id, @RequestBody BaseSupplier supplier) {
        supplier.setId(id);
        supplier.setCode(null);
        validateCreditDays(supplier.getCreditDays());
        supplierMapper.updateById(supplier);
        return Result.ok();
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        supplierMapper.deleteById(id);
        return Result.ok();
    }

    /** 账期天数 0..365；0 = 现结。null 合法（DB 侧 NOT NULL DEFAULT 30 兜底） */
    private void validateCreditDays(Integer days) {
        if (days != null && (days < 0 || days > 365)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "账期天数必须在 0~365 之间");
        }
    }

    private void validate(BaseSupplier supplier) {
        if (!StringUtils.hasText(supplier.getCode())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "供应商编码不能为空");
        }
        if (!StringUtils.hasText(supplier.getName())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "供应商名称不能为空");
        }
        validateCreditDays(supplier.getCreditDays());
        Long count = supplierMapper.selectCount(new LambdaQueryWrapper<BaseSupplier>()
                .eq(BaseSupplier::getCode, supplier.getCode()));
        if (count > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "供应商编码已存在");
        }
    }
}
