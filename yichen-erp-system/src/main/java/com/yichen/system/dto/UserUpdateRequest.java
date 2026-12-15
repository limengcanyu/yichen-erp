package com.yichen.system.dto;

import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;

/**
 * 编辑用户资料（用户名与密码不在此接口修改）。
 * null 表示该字段不修改；roleIds 为 null 表示角色不变，空数组表示清空角色。
 */
@Data
public class UserUpdateRequest {

    @Size(max = 64, message = "姓名长度不能超过 64 位")
    private String realName;

    @Size(max = 20, message = "手机号长度不能超过 20 位")
    private String mobile;

    @Size(max = 128, message = "邮箱长度不能超过 128 位")
    private String email;

    private Long orgId;

    /** ENABLED / DISABLED */
    private String status;

    @Size(max = 500, message = "备注长度不能超过 500 位")
    private String remark;

    private List<Long> roleIds;
}
