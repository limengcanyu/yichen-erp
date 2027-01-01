package com.yichen.base.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDateTime;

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

    /**
     * 归属业务员（{@code sys_user.id}，M84/V80）。
     *
     * <p><b>只是新单的默认带出值</b>，不代表历史应收归谁——改这一列不会动任何已生成的应收
     * （应收有自己的一份快照）。{@code NULL} = 未指定。
     */
    private Long salesmanId;

    /** 展示字段：归属业务员姓名（M84，列表/详情回填，不落库——改人会过期） */
    @TableField(exist = false)
    private String salesmanName;

    /** 暂停发货（M139）：只冻结履约维度，档案仍可查询；与 status 正交 */
    private Boolean blocked;
    /** 暂停发货原因（M139）：暂停时必填，恢复时置 NULL */
    private String blockReason;
    private LocalDateTime blockedAt;
    private Long blockedBy;
}
