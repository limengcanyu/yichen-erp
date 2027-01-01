package com.yichen.base.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 供应商
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("base_supplier")
public class BaseSupplier extends BaseEntity {
    private String code;
    private String name;
    private String contact;
    private String phone;
    private String email;
    private String address;
    /** 账期天数（0=现结），生成应付时 due_date = 入库日 + 该值；NOT NULL DEFAULT 30 */
    private Integer creditDays;
    /** 暂停采购（M138）：仅采购维度冻结，档案仍可查询；与 status 正交 */
    private Boolean blocked;
    /** 暂停采购原因（M138）：暂停时必填，恢复时置 NULL */
    private String blockReason;
    private java.time.LocalDateTime blockedAt;
    private Long blockedBy;
}
