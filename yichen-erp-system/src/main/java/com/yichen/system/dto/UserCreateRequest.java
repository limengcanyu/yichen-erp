package com.yichen.system.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;

/**
 * 新建用户（管理员在用户管理页使用）。
 * 密码长度由 @Size 约束（8-64），字母+数字组合复杂度在 Service 中统一校验。
 */
@Data
public class UserCreateRequest {

    @NotBlank(message = "用户名不能为空")
    @Size(max = 64, message = "用户名长度不能超过 64 位")
    private String username;

    @NotBlank(message = "初始密码不能为空")
    @Size(min = 8, max = 64, message = "密码长度需为 8-64 位")
    private String password;

    @Size(max = 64, message = "姓名长度不能超过 64 位")
    private String realName;

    @Size(max = 20, message = "手机号长度不能超过 20 位")
    private String mobile;

    @Size(max = 128, message = "邮箱长度不能超过 128 位")
    private String email;

    private Long orgId;

    /** 默认 ENABLED */
    private String status;

    @Size(max = 500, message = "备注长度不能超过 500 位")
    private String remark;

    /** 初始角色；为空表示暂不分配角色 */
    private List<Long> roleIds;
}
