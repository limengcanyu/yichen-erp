package com.yichen.system.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.io.Serializable;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 权限/菜单（全局表，不参与租户隔离）
 */
@Data
@TableName("sys_permission")
public class SysPermission implements Serializable {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private Long parentId;

    private String name;

    private String code;

    /** MENU / BUTTON / API */
    private String type;

    private String path;

    private Integer sortNo;

    private String status;

    private LocalDateTime createdTime;
    private LocalDateTime updatedTime;

    @TableLogic
    private Boolean deleted;

    private String remark;

    /** 子节点（树形展示用，非数据库字段） */
    @TableField(exist = false)
    private List<SysPermission> children = new ArrayList<>();
}
