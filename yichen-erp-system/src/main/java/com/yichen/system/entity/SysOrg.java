package com.yichen.system.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 组织架构（树形，parent_id 为空即根节点）
 * 注意：V1 的 sys_org 没有 doc_no 列，与 sys_role 一致——不赋值即不会进入 INSERT 列表。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("sys_org")
public class SysOrg extends BaseEntity {

    private Long parentId;
    private String name;
    private String code;
    private Integer sortNo;
}
