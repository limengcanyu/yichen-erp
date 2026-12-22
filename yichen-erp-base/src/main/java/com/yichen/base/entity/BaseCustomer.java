package com.yichen.base.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * 客户
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("base_customer")
public class BaseCustomer extends BaseEntity {
    private String code;
    private String name;
    private String contact;
    private String phone;
    private String email;
    private String address;
    /**
     * 信用额度：<b>0 = 不控</b>（SAP 语义：未维护额度即不检查），与 creditLimit 配合的是 creditCheck。
     */
    private BigDecimal creditLimit;
    /** 账期天数（0=现结），生成应收时 due_date = 出库日 + 该值；NOT NULL DEFAULT 30 */
    private Integer creditDays;
    /** 超额动作（M47）：WARN 提示放行 / BLOCK 拒绝 */
    private String creditCheck;
    /** 逾期阻断阈值（天，M47）：客户最长逾期天数 ≥ 该值即拒；0 = 不按逾期阻断 */
    private Integer creditOverdueDays;
}
