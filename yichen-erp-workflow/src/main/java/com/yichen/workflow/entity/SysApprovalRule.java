package com.yichen.workflow.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.util.List;

/**
 * 审批规则：单据类型 + 来源 + 金额区间 → 步骤链（M30，V41）。
 *
 * <p>{@code status} 沿用 BaseEntity：`ENABLED` / `DISABLED`。</p>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("sys_approval_rule")
public class SysApprovalRule extends BaseEntity {

    public static final String ENABLED = "ENABLED";
    public static final String DISABLED = "DISABLED";

    /** 规则名，如「采购订单 ≥5 万」 */
    private String name;

    private String bizType;

    /** ALL / MANUAL / EXTERNAL */
    private String source;

    /** 区间左闭 */
    private BigDecimal minAmount;

    /** 区间右开；null = 无上限 */
    private BigDecimal maxAmount;

    /** 数字小的优先 */
    private Integer priority;

    /** 步骤链，只在详情/保存时装配，不落库 */
    @TableField(exist = false)
    private List<SysApprovalStep> steps;

    /** 展示字段：单据类型中文名 */
    @TableField(exist = false)
    private String bizTypeName;
}
