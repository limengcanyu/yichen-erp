package com.yichen.base.dto;

import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;

/**
 * 客户档案可批量变更的字段白名单（M94）。
 *
 * <p>白名单而不是「任意列名」：批量写主数据必须限定在业务确认过的属性上，
 * 编码/名称/联系人这些逐条不同的字段设成同一个值一定是误操作（design D5）。
 *
 * <p>刻意<b>不含</b> {@code status}：客户状态在销售侧一处校验都没有，批量「停用」只改标记
 * 却给人一种「这客户不能下单了」的错觉（design §1.2）。
 */
public enum CustomerBatchField {

    SALESMAN_ID("salesmanId", "归属业务员"),
    CREDIT_DAYS("creditDays", "账期(天)"),
    CREDIT_LIMIT("creditLimit", "信用额度"),
    CREDIT_CHECK("creditCheck", "超额动作"),
    CREDIT_OVERDUE_DAYS("creditOverdueDays", "逾期阈值");

    private final String value;
    private final String label;

    CustomerBatchField(String value, String label) {
        this.value = value;
        this.label = label;
    }

    public String value() {
        return value;
    }

    public String label() {
        return label;
    }

    /** 按前端传来的 field 查；未知字段直接报参数错误，消息里带上原值方便排查 */
    public static CustomerBatchField of(String value) {
        if (value == null || value.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请选择要变更的字段");
        }
        for (CustomerBatchField f : values()) {
            if (f.value.equals(value.trim())) {
                return f;
            }
        }
        throw new BusinessException(ErrorCode.PARAM_ERROR, "不支持批量修改「" + value + "」");
    }
}
