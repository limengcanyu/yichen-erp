package com.yichen.workflow.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 审批规则的步骤：第几步由哪个角色审（M30，V41）。线性、最多 5 步。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("sys_approval_step")
public class SysApprovalStep extends BaseEntity {

    private Long ruleId;

    /** 1..5 */
    private Integer stepNo;

    private String stepName;

    /** sys_role.id */
    private Long roleId;

    /** 展示字段：角色 code（Flowable 的 candidateGroup 用它） */
    @TableField(exist = false)
    private String roleCode;

    /** 展示字段：角色名 */
    @TableField(exist = false)
    private String roleName;
}
