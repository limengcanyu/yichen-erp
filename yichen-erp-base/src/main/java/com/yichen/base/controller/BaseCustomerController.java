package com.yichen.base.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.Result;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;

/**
 * 客户管理
 */
@RestController
@RequestMapping("/api/v1/base/customers")
@RequiredArgsConstructor
public class BaseCustomerController {

    private final BaseCustomerMapper customerMapper;

    @GetMapping
    public Result<IPage<BaseCustomer>> list(@RequestParam(defaultValue = "1") long pageNum,
                                            @RequestParam(defaultValue = "20") long pageSize,
                                            @RequestParam(required = false) String keyword,
                                            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime updatedTimeAfter) {
        LambdaQueryWrapper<BaseCustomer> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            wrapper.and(w -> w.like(BaseCustomer::getCode, keyword)
                    .or().like(BaseCustomer::getName, keyword)
                    .or().like(BaseCustomer::getContact, keyword)
                    .or().like(BaseCustomer::getPhone, keyword));
        }
        if (updatedTimeAfter != null) {
            wrapper.ge(BaseCustomer::getUpdatedTime, updatedTimeAfter).orderByAsc(BaseCustomer::getUpdatedTime);
        } else {
            wrapper.orderByDesc(BaseCustomer::getCreatedTime);
        }
        return Result.ok(customerMapper.selectPage(new Page<>(pageNum, pageSize), wrapper));
    }

    @PostMapping
    public Result<BaseCustomer> create(@RequestBody BaseCustomer customer) {
        validate(customer);
        customer.setId(null);
        customer.setStatus("ENABLED");
        customerMapper.insert(customer);
        return Result.ok(customer);
    }

    @PutMapping("/{id}")
    public Result<Void> update(@PathVariable Long id, @RequestBody BaseCustomer customer) {
        customer.setId(id);
        customer.setCode(null);
        validateCreditDays(customer.getCreditDays());
        customerMapper.updateById(customer);
        return Result.ok();
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        customerMapper.deleteById(id);
        return Result.ok();
    }

    /** 账期天数 0..365；0 = 现结。null 合法（DB 侧 NOT NULL DEFAULT 30 兜底） */
    private void validateCreditDays(Integer days) {
        if (days != null && (days < 0 || days > 365)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "账期天数必须在 0~365 之间");
        }
    }

    private void validate(BaseCustomer customer) {
        if (!StringUtils.hasText(customer.getCode())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "客户编码不能为空");
        }
        if (!StringUtils.hasText(customer.getName())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "客户名称不能为空");
        }
        validateCreditDays(customer.getCreditDays());
        Long count = customerMapper.selectCount(new LambdaQueryWrapper<BaseCustomer>()
                .eq(BaseCustomer::getCode, customer.getCode()));
        if (count > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "客户编码已存在");
        }
    }
}
