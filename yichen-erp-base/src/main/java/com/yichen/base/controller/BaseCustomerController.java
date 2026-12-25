package com.yichen.base.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.base.dto.CustomerCreditRequest;
import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.Result;
import com.yichen.common.spi.UserDisplayPort;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 客户管理
 */
@RestController
@RequestMapping("/api/v1/base/customers")
@RequiredArgsConstructor
public class BaseCustomerController {

    private final BaseCustomerMapper customerMapper;

    /** 用户档案（M84 归属业务员姓名回填 + 校验）。多实现保护见坑 53。 */
    private final org.springframework.beans.factory.ObjectProvider<UserDisplayPort> userPortProvider;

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
        IPage<BaseCustomer> page = customerMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
        fillSalesmanNames(page.getRecords());
        return Result.ok(page);
    }

    /**
     * 回填归属业务员姓名（M84）。取不到组件就跳过——列表少一列名字，不该整个接口失败。
     * <p>「归属不落库、只回填」是硬规矩：姓名会变（改人社、离职），冗余列必然过期（坑 58 / design D14）。
     */
    private void fillSalesmanNames(java.util.List<BaseCustomer> rows) {
        if (rows == null || rows.isEmpty()) return;
        java.util.List<Long> ids = rows.stream().map(BaseCustomer::getSalesmanId)
                .filter(java.util.Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) return;
        UserDisplayPort port = userPortProvider.orderedStream().findFirst().orElse(null);
        if (port == null) return;
        java.util.Map<Long, String> names = port.displayNames(ids);
        for (BaseCustomer c : rows) {
            if (c.getSalesmanId() != null) c.setSalesmanName(names.get(c.getSalesmanId()));
        }
    }

    @PostMapping
    public Result<BaseCustomer> create(@RequestBody BaseCustomer customer) {
        validate(customer);
        validateSalesman(customer.getSalesmanId());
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
        validateSalesman(customer.getSalesmanId());
        customerMapper.updateById(customer);
        return Result.ok();
    }

    /**
     * 信用额度调整（M47）：只改「额度 / 超额动作 / 逾期阈值」三列。
     * <p>不碰 {@code creditDays}——账期属于 M38 的口径，改它会影响应收 due_date 的生成，
     * 必须走客户编辑（PUT /{id}）这条完整校验路径。用 lambdaUpdate 显式 set 三列，
     * 顺便补 updatedTime（坑 37：{@code update(entity, wrapper)} 不触发 MetaObjectHandler）。</p>
     */
    @PutMapping("/{id}/credit")
    @PreAuthorize("hasAnyAuthority('base:customer', 'sales:credit:edit')")
    public Result<Void> updateCredit(@PathVariable Long id, @RequestBody CustomerCreditRequest req) {
        BaseCustomer customer = customerMapper.selectById(id);
        if (customer == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "客户不存在");
        }
        BigDecimal limit = req.getCreditLimit() == null ? BigDecimal.ZERO : req.getCreditLimit();
        if (limit.signum() < 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "信用额度不能为负数");
        }
        String check = StringUtils.hasText(req.getCreditCheck()) ? req.getCreditCheck() : "BLOCK";
        if (!"WARN".equals(check) && !"BLOCK".equals(check)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "超额动作只能是 WARN（提示）或 BLOCK（拒绝）");
        }
        int overdueDays = req.getCreditOverdueDays() == null ? 0 : req.getCreditOverdueDays();
        if (overdueDays < 0 || overdueDays > 365) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "逾期阻断阈值必须在 0~365 之间");
        }
        customerMapper.update(null, new LambdaUpdateWrapper<BaseCustomer>()
                .eq(BaseCustomer::getId, id)
                .set(BaseCustomer::getCreditLimit, limit)
                .set(BaseCustomer::getCreditCheck, check)
                .set(BaseCustomer::getCreditOverdueDays, overdueDays)
                .set(BaseCustomer::getUpdatedTime, LocalDateTime.now()));
        return Result.ok();
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        customerMapper.deleteById(id);
        return Result.ok();
    }

    /**
     * 归属业务员必须是存在的用户（M84）。
     *
     * <p>{@code null} 合法（未指定），表示「不改」而不是「清空」——与 {@code code} 的处理一致。
     * 客户归属<b>不支持清空</b>：清空后这个客户的新单就没有默认签单人，
     * 而历史应收还挂在人头上，会出现「客户无归属、账还归某人」的怪状态（design §11 偏差）。
     * <p>取不到用户组件时跳过校验，不拦客户维护（坑 65）。
     */
    private void validateSalesman(Long salesmanId) {
        if (salesmanId == null) return;
        UserDisplayPort port = userPortProvider.orderedStream().findFirst().orElse(null);
        if (port == null) return;
        if (port.load(java.util.List.of(salesmanId)).isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "指定的业务员不存在");
        }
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
