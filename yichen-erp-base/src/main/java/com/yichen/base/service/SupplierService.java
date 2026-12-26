package com.yichen.base.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 供应商主数据（M93 从 {@code BaseSupplierController} 下沉）。
 *
 * <p>校验下沉的理由见 {@link MaterialService}。额外提供一个给物料导入用的
 * {@link #idsByCodes}：物料的「默认供应商编码」列要在这里翻译成 id。
 */
@Service
@RequiredArgsConstructor
public class SupplierService {

    private final BaseSupplierMapper supplierMapper;

    public IPage<BaseSupplier> page(long pageNum, long pageSize, String keyword, LocalDateTime updatedTimeAfter) {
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
        return supplierMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
    }

    public BaseSupplier create(BaseSupplier supplier) {
        throwIfInvalid(supplier);
        if (codeExists(supplier.getCode())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "供应商编码已存在");
        }
        supplier.setId(null);
        supplier.setStatus("ENABLED");
        supplierMapper.insert(supplier);
        return supplier;
    }

    /**
     * 导入用写入（M93）：内核已批量查重、跑过 {@link #checkFields}，不再逐条 {@code codeExists}。
     * {@code status=ENABLED} 与手工新建一致（§5.5）。
     */
    public BaseSupplier insertAfterBatchCheck(BaseSupplier supplier) {
        supplier.setId(null);
        supplier.setStatus("ENABLED");
        supplierMapper.insert(supplier);
        return supplier;
    }

    public void update(Long id, BaseSupplier supplier) {
        supplier.setId(id);
        supplier.setCode(null);
        validateCreditDays(supplier.getCreditDays());
        supplierMapper.updateById(supplier);
    }

    public void delete(Long id) {
        supplierMapper.deleteById(id);
    }

    /** 字段级业务校验：返回全部问题，不抛异常 */
    public List<String> checkFields(BaseSupplier supplier) {
        List<String> errors = new ArrayList<>();
        if (!StringUtils.hasText(supplier.getCode())) {
            errors.add("供应商编码不能为空");
        }
        if (!StringUtils.hasText(supplier.getName())) {
            errors.add("供应商名称不能为空");
        }
        Integer days = supplier.getCreditDays();
        if (days != null && (days < 0 || days > 365)) {
            errors.add("账期天数必须在 0~365 之间");
        }
        return errors;
    }

    public void throwIfInvalid(BaseSupplier supplier) {
        List<String> errors = checkFields(supplier);
        if (!errors.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, errors.get(0));
        }
    }

    /** 账期天数 0..365；0 = 现结。null 合法（DB 侧 NOT NULL DEFAULT 30 兜底） */
    public void validateCreditDays(Integer days) {
        if (days != null && (days < 0 || days > 365)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "账期天数必须在 0~365 之间");
        }
    }

    public boolean codeExists(String code) {
        if (!StringUtils.hasText(code)) {
            return false;
        }
        return supplierMapper.selectCount(new LambdaQueryWrapper<BaseSupplier>()
                .eq(BaseSupplier::getCode, code)) > 0;
    }

    /** 批量查已有编码（导入用）：500 一批 {@code IN} */
    public Set<String> existingCodes(Collection<String> codes) {
        Set<String> found = new LinkedHashSet<>();
        if (codes == null || codes.isEmpty()) {
            return found;
        }
        List<String> distinct = new ArrayList<>(new HashSet<>(codes));
        distinct.removeIf(code -> !StringUtils.hasText(code));
        for (int from = 0; from < distinct.size(); from += 500) {
            List<String> chunk = distinct.subList(from, Math.min(from + 500, distinct.size()));
            supplierMapper.selectList(new LambdaQueryWrapper<BaseSupplier>()
                            .select(BaseSupplier::getCode)
                            .in(BaseSupplier::getCode, chunk))
                    .forEach(s -> found.add(s.getCode()));
        }
        return found;
    }

    /**
     * 按编码精确批量取 id（M93 物料导入「默认供应商编码」列用）。
     * <p>不存在或已删除的编码不出现在结果里，由调用方判定「这一行填的供应商不存在」。
     */
    public java.util.Map<String, Long> idsByCodes(Collection<String> codes) {
        java.util.Map<String, Long> result = new java.util.HashMap<>();
        if (codes == null || codes.isEmpty()) {
            return result;
        }
        List<String> distinct = new ArrayList<>(new HashSet<>(codes));
        distinct.removeIf(code -> !StringUtils.hasText(code));
        for (int from = 0; from < distinct.size(); from += 500) {
            List<String> chunk = distinct.subList(from, Math.min(from + 500, distinct.size()));
            supplierMapper.selectList(new LambdaQueryWrapper<BaseSupplier>()
                            .select(BaseSupplier::getId, BaseSupplier::getCode)
                            .in(BaseSupplier::getCode, chunk))
                    .forEach(s -> result.put(s.getCode(), s.getId()));
        }
        return result;
    }
}
