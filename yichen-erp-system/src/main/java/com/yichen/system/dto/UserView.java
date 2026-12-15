package com.yichen.system.dto;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 用户管理列表/详情返回结构（不含 password 等敏感字段），附带角色信息。
 */
@Data
public class UserView {

    private Long id;
    private String username;
    private String realName;
    private String mobile;
    private String email;
    private Long orgId;
    private String status;
    private String remark;
    private LocalDateTime createdTime;
    private LocalDateTime updatedTime;
    private List<Long> roleIds;
    private List<String> roleNames;
}
