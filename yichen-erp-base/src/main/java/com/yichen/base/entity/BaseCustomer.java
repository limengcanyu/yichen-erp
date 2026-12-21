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
    private BigDecimal creditLimit;
    /** 账期天数（0=现结），生成应收时 due_date = 出库日 + 该值；NOT NULL DEFAULT 30 */
    private Integer creditDays;
}
