package com.yichen.system.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 系统用户
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("sys_user")
public class SysUser extends BaseEntity {

    private String username;
    private String password;
    private String realName;
    private String mobile;
    private String email;
    private Long orgId;

    /** 界面偏好：与前端 data-theme / data-density / data-radius 一一对应 */
    private String prefTheme;
    private String prefDensity;
    private String prefRadius;
}
