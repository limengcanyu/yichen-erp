package com.yichen.base.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.base.dto.CustomerCreditRequest;
import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.UserDisplayPort;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 客户主数据（M93 从 {@code BaseCustomerController} 下沉）。
 *
 * <p>校验下沉的理由见 {@link MaterialService}。客户这边多两件事：归属业务员的<b>存在性校验</b>
 * 与姓名<b>回填</b>——都依赖 {@link UserDisplayPort}，用 {@link ObjectProvider} 懒取
 * （多实现保护见坑 53；取不到组件就跳过，不因此拦客户维护，见坑 65）。
 */
@Service
@RequiredArgsConstructor
public class CustomerService {

    private static final String STATUS_ENABLED = "ENABLED";
    private static final String STATUS_DISABLED = "DISABLED";

    private final BaseCustomerMapper customerMapper;

    /** 用户档案（M84 归属业务员姓名回填 + 校验）。多实现保护见坑 53。 */
    private final ObjectProvider<UserDisplayPort> userPortProvider;

    public IPage<BaseCustomer> page(long pageNum, long pageSize, String keyword, LocalDateTime updatedTimeAfter) {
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
        return page;
    }

    /**
     * 回填归属业务员姓名（M84）。取不到组件就跳过——列表少一列名字，不该整个接口失败。
     * <p>「归属不落库、只回填」是硬规矩：姓名会变（改人社、离职），冗余列必然过期（坑 58 / design D14）。
     */
    public void fillSalesmanNames(List<BaseCustomer> rows) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        List<Long> ids = rows.stream().map(BaseCustomer::getSalesmanId)
                .filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return;
        }
        UserDisplayPort port = userPortProvider.orderedStream().findFirst().orElse(null);
        if (port == null) {
            return;
        }
        Map<Long, String> names = port.displayNames(ids);
        for (BaseCustomer c : rows) {
            if (c.getSalesmanId() != null) {
                c.setSalesmanName(names.get(c.getSalesmanId()));
            }
        }
    }

    public BaseCustomer create(BaseCustomer customer) {
        throwIfInvalid(customer);
        validateSalesman(customer.getSalesmanId());
        if (codeExists(customer.getCode())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "客户编码已存在");
        }
        customer.setId(null);
        customer.setStatus("ENABLED");
        customerMapper.insert(customer);
        return customer;
    }

    /**
     * 导入用写入（M93）：内核已批量查重、跑过 {@link #checkFields}，
     * 业务员也已在导入侧按登录名翻译成 id，这里不再逐条 {@code codeExists} / {@code validateSalesman}
     * （否则 5000 行多 1 万次往返）。{@code status=ENABLED} 与手工新建一致（§5.5）。
     */
    public BaseCustomer insertAfterBatchCheck(BaseCustomer customer) {
        customer.setId(null);
        customer.setStatus("ENABLED");
        customerMapper.insert(customer);
        return customer;
    }

    public void update(Long id, BaseCustomer customer) {
        customer.setId(id);
        customer.setCode(null);
        // M139：准入状态只能走 block / unblock / disable / enable 四个专用端点。
        // 编辑弹窗是整行回填（坑 251），不清这几列等于给「能编辑档案的人」留了改状态的后门。
        customer.setStatus(null);
        customer.setBlocked(null);
        customer.setBlockReason(null);
        customer.setBlockedAt(null);
        customer.setBlockedBy(null);
        validateCreditDays(customer.getCreditDays());
        validateSalesman(customer.getSalesmanId());
        customerMapper.updateById(customer);
    }

    /**
     * 信用额度调整（M47）：只改「额度 / 超额动作 / 逾期阈值」三列。
     * <p>不碰 {@code creditDays}——账期属于 M38 的口径，改它会影响应收 due_date 的生成，
     * 必须走客户编辑（PUT /{id}）这条完整校验路径。用 lambdaUpdate 显式 set 三列，
     * 顺便补 updatedTime（坑 37：{@code update(entity, wrapper)} 不触发 MetaObjectHandler）。</p>
     */
    public void updateCredit(Long id, CustomerCreditRequest req) {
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
    }

    public void delete(Long id) {
        customerMapper.deleteById(id);
    }

    // ------------------------------------------------------------------ 准入（M139）

    /**
     * 销售准入校验（M139）：新建销售单据与出库审核（真发货）前必须过这一关。
     *
     * <p>与 M138 供应商准入同构，但拦截面更宽——「暂停发货」的业务含义就是别把货发出去，
     * 所以除了建单，还要拦出库审核（设计 D2）。
     * <p>与「风控查不到就放行」（坑 65）刻意不同：客户 id 是销售单据必填外键，查不到就是脏数据，照旧 10001。
     *
     * @throws BusinessException 10001 不存在；30009 已停用；30010 已暂停发货
     */
    public BaseCustomer requireShippable(Long id) {
        if (id == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "客户不能为空");
        }
        BaseCustomer customer = customerMapper.selectById(id);
        if (customer == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "客户不存在: " + id);
        }
        if (!STATUS_ENABLED.equals(customer.getStatus())) {
            throw new BusinessException(ErrorCode.CUSTOMER_DISABLED,
                    "客户 " + customer.getCode() + " 已停用，不能新建销售单据或发货；如需继续合作请先在客户档案启用");
        }
        return customer;
    }

    /** 暂停发货（M139）：原因必填 1~200 字；重复暂停 = 覆盖原因并刷新时间与操作人（幂等） */
    public void block(Long id, String reason) {
        BaseCustomer customer = requireExists(id);
        String trimmed = reason == null ? null : reason.trim();
        if (!StringUtils.hasText(trimmed)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "暂停发货必须填写原因");
        }
        if (trimmed.length() > 200) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "暂停发货原因不能超过 200 字");
        }
        if (Boolean.TRUE.equals(customer.getBlocked()) && trimmed.equals(customer.getBlockReason())) {
            return;
        }
        Long operator = currentUserId();
        customerMapper.update(null, new LambdaUpdateWrapper<BaseCustomer>()
                .eq(BaseCustomer::getId, id)
                .set(BaseCustomer::getBlocked, true)
                .set(BaseCustomer::getBlockReason, trimmed)
                .set(BaseCustomer::getBlockedAt, LocalDateTime.now())
                .set(BaseCustomer::getBlockedBy, operator)
                .set(BaseCustomer::getUpdatedTime, LocalDateTime.now())
                .set(BaseCustomer::getUpdatedBy, operator));
    }

    /**
     * 恢复发货（M139）：四个字段必须**真的清空**。
     * <p>{@code update(entity, wrapper)} 不触发 {@code MetaObjectHandler}（坑 37），所以时间与操作人显式 set；
     * 原因/时间/操作人一律 set null——写成 {@code setBlockReason(null)+updateById} 会被静默跳过（坑 61）。
     */
    public void unblock(Long id) {
        BaseCustomer customer = requireExists(id);
        if (!Boolean.TRUE.equals(customer.getBlocked()) && customer.getBlockReason() == null
                && customer.getBlockedAt() == null && customer.getBlockedBy() == null) {
            return;
        }
        Long operator = currentUserId();
        customerMapper.update(null, new LambdaUpdateWrapper<BaseCustomer>()
                .eq(BaseCustomer::getId, id)
                .set(BaseCustomer::getBlocked, false)
                .set(BaseCustomer::getBlockReason, null)
                .set(BaseCustomer::getBlockedAt, null)
                .set(BaseCustomer::getBlockedBy, null)
                .set(BaseCustomer::getUpdatedTime, LocalDateTime.now())
                .set(BaseCustomer::getUpdatedBy, operator));
    }

    /** 停用档案（M139）：整档停用后不能新建销售单据或发货；幂等 */
    public void disable(Long id) {
        changeStatus(id, STATUS_DISABLED);
    }

    /** 启用档案（M139）：取消停用；不影响暂停发货标记（两者正交）；幂等 */
    public void enable(Long id) {
        changeStatus(id, STATUS_ENABLED);
    }

    private void changeStatus(Long id, String target) {
        BaseCustomer customer = requireExists(id);
        if (target.equals(customer.getStatus())) {
            return;
        }
        Long operator = currentUserId();
        customerMapper.update(null, new LambdaUpdateWrapper<BaseCustomer>()
                .eq(BaseCustomer::getId, id)
                .set(BaseCustomer::getStatus, target)
                .set(BaseCustomer::getUpdatedTime, LocalDateTime.now())
                .set(BaseCustomer::getUpdatedBy, operator));
    }

    private BaseCustomer requireExists(Long id) {
        BaseCustomer customer = id == null ? null : customerMapper.selectById(id);
        if (customer == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "客户不存在: " + id);
        }
        return customer;
    }

    /** 当前登录用户 id（JWT 过滤器把 userId 放 principal）；测试/开放接口无认证时返回 null */
    private Long currentUserId() {
        var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getPrincipal() instanceof Long userId ? userId : null;
    }

    /**
     * 字段级业务校验：返回全部问题，不抛异常。
     * <p>含 M38 的账期口径（0~365）——它一直是业务规则，不是导入独有的检查。
     */
    public List<String> checkFields(BaseCustomer customer) {
        List<String> errors = new ArrayList<>();
        if (!StringUtils.hasText(customer.getCode())) {
            errors.add("客户编码不能为空");
        }
        if (!StringUtils.hasText(customer.getName())) {
            errors.add("客户名称不能为空");
        }
        Integer days = customer.getCreditDays();
        if (days != null && (days < 0 || days > 365)) {
            errors.add("账期天数必须在 0~365 之间");
        }
        return errors;
    }

    public void throwIfInvalid(BaseCustomer customer) {
        List<String> errors = checkFields(customer);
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

    /**
     * 归属业务员必须是存在的用户（M84）。
     *
     * <p>{@code null} 合法（未指定），表示「不改」而不是「清空」——与 {@code code} 的处理一致。
     * 客户归属<b>不支持清空</b>：清空后这个客户的新单就没有默认签单人，
     * 而历史应收还挂在人头上，会出现「客户无归属、账还归某人」的怪状态（design §11 偏差）。
     * <p>取不到用户组件时跳过校验，不拦客户维护（坑 65）。
     */
    public void validateSalesman(Long salesmanId) {
        if (salesmanId == null) {
            return;
        }
        UserDisplayPort port = userPortProvider.orderedStream().findFirst().orElse(null);
        if (port == null) {
            return;
        }
        if (port.load(List.of(salesmanId)).isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "指定的业务员不存在");
        }
    }

    public boolean codeExists(String code) {
        if (!StringUtils.hasText(code)) {
            return false;
        }
        return customerMapper.selectCount(new LambdaQueryWrapper<BaseCustomer>()
                .eq(BaseCustomer::getCode, code)) > 0;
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
            customerMapper.selectList(new LambdaQueryWrapper<BaseCustomer>()
                            .select(BaseCustomer::getCode)
                            .in(BaseCustomer::getCode, chunk))
                    .forEach(c -> found.add(c.getCode()));
        }
        return found;
    }
}
