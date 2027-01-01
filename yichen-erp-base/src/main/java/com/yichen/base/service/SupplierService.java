package com.yichen.base.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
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

    /** 档案状态（BaseEntity.status 在本表上的取值，M138 起可停用） */
    private static final String STATUS_ENABLED = "ENABLED";
    private static final String STATUS_DISABLED = "DISABLED";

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
        supplier.setStatus(STATUS_ENABLED);
        supplier.setBlocked(false);
        supplierMapper.insert(supplier);
        return supplier;
    }

    /**
     * 导入用写入（M93）：内核已批量查重、跑过 {@link #checkFields}，不再逐条 {@code codeExists}。
     * {@code status=ENABLED} 与手工新建一致（§5.5）。
     */
    public BaseSupplier insertAfterBatchCheck(BaseSupplier supplier) {
        supplier.setId(null);
        supplier.setStatus(STATUS_ENABLED);
        supplier.setBlocked(false);
        supplierMapper.insert(supplier);
        return supplier;
    }

    /**
     * 编辑档案（M138）：把这四个「准入状态」字段一律清掉再落库。
     * <p>理由：编辑弹窗是整行回填（{@code openEdit} 展开 row），行里带着 {@code blocked=true} 与原因，
     * 一旦原样提交并经 {@code updateById} 回写，就成了「不经 {@code base:supplier:status} 权限改冻结状态」的后门；
     * 而且 {@code updateById} 跳 null，恢复时清不掉原因（坑 61）。状态只走 {@link #block}/{@link #unblock}/
     * {@link #disable}/{@link #enable} 四个端点。
     */
    public void update(Long id, BaseSupplier supplier) {
        supplier.setId(id);
        supplier.setCode(null);
        supplier.setStatus(null);
        supplier.setBlocked(null);
        supplier.setBlockReason(null);
        supplier.setBlockedAt(null);
        supplier.setBlockedBy(null);
        validateCreditDays(supplier.getCreditDays());
        supplierMapper.updateById(supplier);
    }

    public void delete(Long id) {
        supplierMapper.deleteById(id);
    }

    // ------------------------------------------------------------------ 准入（M138）

    /**
     * 采购准入校验（M138）：采购单据保存前必须过这一关。
     *
     * <p>与「风控查不到就放行」（坑 65）刻意不同：供应商 id 是单据必填外键，查不到就是脏数据，照旧 10001 拒绝。
     *
     * @throws BusinessException 10001 不存在；30007 已停用；30008 已暂停采购
     */
    public BaseSupplier requirePurchasable(Long id) {
        if (id == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "供应商不能为空");
        }
        BaseSupplier supplier = supplierMapper.selectById(id);
        if (supplier == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "供应商不存在: " + id);
        }
        if (!STATUS_ENABLED.equals(supplier.getStatus())) {
            throw new BusinessException(ErrorCode.SUPPLIER_DISABLED,
                    "供应商 " + supplier.getCode() + " 已停用，不能用于采购单据；如需继续合作请先在供应商档案启用");
        }
        if (Boolean.TRUE.equals(supplier.getBlocked())) {
            String reason = StringUtils.hasText(supplier.getBlockReason()) ? supplier.getBlockReason() : "未填写";
            throw new BusinessException(ErrorCode.SUPPLIER_BLOCKED,
                    "供应商 " + supplier.getCode() + " 已暂停采购（原因：" + reason + "），请先在供应商档案恢复采购");
        }
        return supplier;
    }

    /** 暂停采购（M138）：原因必填 1~200 字；重复暂停 = 覆盖原因并刷新时间与操作人（幂等） */
    public void block(Long id, String reason) {
        BaseSupplier supplier = requireExists(id);
        String trimmed = reason == null ? null : reason.trim();
        if (!StringUtils.hasText(trimmed)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "暂停采购必须填写原因");
        }
        if (trimmed.length() > 200) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "暂停采购原因不能超过 200 字");
        }
        if (Boolean.TRUE.equals(supplier.getBlocked()) && trimmed.equals(supplier.getBlockReason())) {
            return;
        }
        Long operator = currentUserId();
        supplierMapper.update(null, new LambdaUpdateWrapper<BaseSupplier>()
                .eq(BaseSupplier::getId, id)
                .set(BaseSupplier::getBlocked, true)
                .set(BaseSupplier::getBlockReason, trimmed)
                .set(BaseSupplier::getBlockedAt, LocalDateTime.now())
                .set(BaseSupplier::getBlockedBy, operator)
                .set(BaseSupplier::getUpdatedTime, LocalDateTime.now())
                .set(BaseSupplier::getUpdatedBy, operator));
    }

    /**
     * 恢复采购（M138）：四个字段必须**真的清空**。
     * <p>{@code update(entity, wrapper)} 不触发 {@code MetaObjectHandler}（坑 37），所以时间与操作人显式 set；
     * 原因/时间/操作人一律 set null——写成 {@code setBlockReason(null)+updateById} 会被静默跳过（坑 61）。
     */
    public void unblock(Long id) {
        BaseSupplier supplier = requireExists(id);
        if (!Boolean.TRUE.equals(supplier.getBlocked()) && supplier.getBlockReason() == null
                && supplier.getBlockedAt() == null && supplier.getBlockedBy() == null) {
            return;
        }
        Long operator = currentUserId();
        supplierMapper.update(null, new LambdaUpdateWrapper<BaseSupplier>()
                .eq(BaseSupplier::getId, id)
                .set(BaseSupplier::getBlocked, false)
                .set(BaseSupplier::getBlockReason, null)
                .set(BaseSupplier::getBlockedAt, null)
                .set(BaseSupplier::getBlockedBy, null)
                .set(BaseSupplier::getUpdatedTime, LocalDateTime.now())
                .set(BaseSupplier::getUpdatedBy, operator));
    }

    /** 停用档案（M138）：整档停用后不能用于采购单据；幂等 */
    public void disable(Long id) {
        changeStatus(id, STATUS_DISABLED);
    }

    /** 启用档案（M138）：取消停用；不影响暂停采购标记（两者正交）；幂等 */
    public void enable(Long id) {
        changeStatus(id, STATUS_ENABLED);
    }

    private void changeStatus(Long id, String target) {
        BaseSupplier supplier = requireExists(id);
        if (target.equals(supplier.getStatus())) {
            return;
        }
        Long operator = currentUserId();
        supplierMapper.update(null, new LambdaUpdateWrapper<BaseSupplier>()
                .eq(BaseSupplier::getId, id)
                .set(BaseSupplier::getStatus, target)
                .set(BaseSupplier::getUpdatedTime, LocalDateTime.now())
                .set(BaseSupplier::getUpdatedBy, operator));
    }

    private BaseSupplier requireExists(Long id) {
        BaseSupplier supplier = id == null ? null : supplierMapper.selectById(id);
        if (supplier == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "供应商不存在: " + id);
        }
        return supplier;
    }

    /** 当前登录用户 id（JWT 过滤器把 userId 放 principal）；测试/开放接口无认证时返回 null */
    private Long currentUserId() {
        var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getPrincipal() instanceof Long userId ? userId : null;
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
