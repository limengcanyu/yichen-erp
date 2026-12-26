package com.yichen.base.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.yichen.base.dto.CustomerBatchField;
import com.yichen.base.dto.CustomerBatchUpdateRequest;
import com.yichen.base.dto.CustomerBatchUpdateResult;
import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 客户档案批量变更（M94）。
 *
 * <p>流程固定为「全量校验 → 比出真正要改的行 → 一条 SQL 写」：校验全部发生在写库之前，
 * 所以不需要 {@code @Transactional}，也不存在「写了一半」的中间态（design D8/D9）。
 *
 * <p>值已经等于目标的行<b>不写库</b>：{@code updated_time} 一抖，开放平台按它做的增量同步
 * 就会把整批客户重拉一遍（design §2D）。
 */
@Service
@RequiredArgsConstructor
public class CustomerBatchUpdateService {

    /** 一次最多变更的行数（design D11：硬编码，不配置化） */
    private static final int MAX_ROWS = 200;

    /** 报错时最多点名的缺失 id 个数 */
    private static final int MISSING_PREVIEW = 5;

    private final BaseCustomerMapper customerMapper;
    private final CustomerService customerService;

    public CustomerBatchUpdateResult execute(CustomerBatchUpdateRequest req) {
        List<Long> ids = normalizeIds(req);
        CustomerBatchField field = CustomerBatchField.of(req.field());
        Object target = parse(field, req.value());

        // 查全字段实体：动态列名要绕 MP 3.5.5 的 QueryWrapper 字符串重载（坑 182），
        // 200 行实体的开销可以忽略，换来直接用 getter 比较现值
        List<BaseCustomer> rows = customerMapper.selectList(new LambdaQueryWrapper<BaseCustomer>()
                .in(BaseCustomer::getId, ids));
        if (rows.size() < ids.size()) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "客户不存在或已删除：" + missingIds(ids, rows));
        }

        List<Long> toChange = new ArrayList<>();
        int unchanged = 0;
        for (BaseCustomer row : rows) {
            if (sameValue(row, field, target)) {
                unchanged++;
            } else {
                toChange.add(row.getId());
            }
        }
        if (toChange.isEmpty()) {
            return new CustomerBatchUpdateResult(ids.size(), 0, unchanged);
        }

        LambdaUpdateWrapper<BaseCustomer> wrapper = new LambdaUpdateWrapper<>();
        // update(entity, wrapper) 不触发 MetaObjectHandler，updated_time 必须显式 set（坑 37）
        wrapper.in(BaseCustomer::getId, toChange).set(BaseCustomer::getUpdatedTime, LocalDateTime.now());
        switch (field) {
            case SALESMAN_ID -> wrapper.set(BaseCustomer::getSalesmanId, (Long) target);
            case CREDIT_DAYS -> wrapper.set(BaseCustomer::getCreditDays, (Integer) target);
            case CREDIT_LIMIT -> wrapper.set(BaseCustomer::getCreditLimit, (BigDecimal) target);
            case CREDIT_CHECK -> wrapper.set(BaseCustomer::getCreditCheck, (String) target);
            case CREDIT_OVERDUE_DAYS -> wrapper.set(BaseCustomer::getCreditOverdueDays, (Integer) target);
        }
        customerMapper.update(null, wrapper);
        return new CustomerBatchUpdateResult(ids.size(), toChange.size(), unchanged);
    }

    /** 去 null、去重；空与超限在这里就挡住，不进 SQL */
    private List<Long> normalizeIds(CustomerBatchUpdateRequest req) {
        if (req == null || req.ids() == null || req.ids().isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请先选择客户");
        }
        List<Long> ids = req.ids().stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请先选择客户");
        }
        if (ids.size() > MAX_ROWS) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "一次最多变更 " + MAX_ROWS + " 个客户，请分批操作");
        }
        return ids;
    }

    private String missingIds(List<Long> ids, List<BaseCustomer> rows) {
        Set<Long> found = rows.stream().map(BaseCustomer::getId).collect(Collectors.toSet());
        return ids.stream()
                .filter(id -> !found.contains(id))
                .limit(MISSING_PREVIEW)
                .map(String::valueOf)
                .collect(Collectors.joining("、"));
    }

    /**
     * 按字段解析并校验新值，返回「库里会存成什么样」的目标对象。
     *
     * <p>空值一律拒：{@code validateCreditDays(null)} 与 {@code validateSalesman(null)}
     * 在单条更新里是合法的「不改」，落到批量场景会静默写成「什么都没变」（design §5）。
     */
    private Object parse(CustomerBatchField field, String raw) {
        if (!StringUtils.hasText(raw)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请填新的「" + field.label() + "」");
        }
        String value = raw.trim();
        return switch (field) {
            case SALESMAN_ID -> {
                Long salesmanId = parseLong(value, field);
                customerService.validateSalesman(salesmanId);
                yield salesmanId;
            }
            case CREDIT_DAYS -> {
                Integer days = parseInt(value, field);
                customerService.validateCreditDays(days);
                yield days;
            }
            case CREDIT_OVERDUE_DAYS -> {
                Integer days = parseInt(value, field);
                if (days < 0 || days > 365) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR, "逾期阈值必须在 0~365 之间");
                }
                yield days;
            }
            case CREDIT_LIMIT -> {
                BigDecimal amount;
                try {
                    amount = new BigDecimal(value);
                } catch (NumberFormatException e) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR, "信用额度必须是数字");
                }
                if (amount.signum() < 0) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR, "信用额度不能为负数");
                }
                try {
                    yield amount.setScale(4, RoundingMode.UNNECESSARY);
                } catch (ArithmeticException e) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR, "信用额度最多 4 位小数");
                }
            }
            case CREDIT_CHECK -> {
                String action = value.toUpperCase(Locale.ROOT);
                if (!"WARN".equals(action) && !"BLOCK".equals(action)) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR, "超额动作只能是 WARN 或 BLOCK");
                }
                yield action;
            }
        };
    }

    private Long parseLong(String value, CustomerBatchField field) {
        try {
            return Long.valueOf(value);
        } catch (NumberFormatException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "「" + field.label() + "」必须是数字");
        }
    }

    private Integer parseInt(String value, CustomerBatchField field) {
        try {
            return Integer.valueOf(value);
        } catch (NumberFormatException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "「" + field.label() + "」必须是整数");
        }
    }

    /**
     * 现值是否已经等于目标值。
     *
     * <p>{@code creditLimit} 必须用 {@code compareTo}：库里是 {@code DECIMAL(18,4)}，
     * 读出来是 {@code 1000.0000}，{@code equals} 与目标 {@code 1000.0000} 之外的形态
     * （如整数串）比较永远不等，跳过逻辑会形同虚设（design §4.2）。
     */
    private boolean sameValue(BaseCustomer row, CustomerBatchField field, Object target) {
        return switch (field) {
            case SALESMAN_ID -> Objects.equals(row.getSalesmanId(), target);
            case CREDIT_DAYS -> Objects.equals(row.getCreditDays(), target);
            case CREDIT_OVERDUE_DAYS -> Objects.equals(row.getCreditOverdueDays(), target);
            case CREDIT_LIMIT -> row.getCreditLimit() != null
                    && ((BigDecimal) target).compareTo(row.getCreditLimit()) == 0;
            case CREDIT_CHECK -> Objects.equals(row.getCreditCheck(), target);
        };
    }
}
