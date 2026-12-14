package com.yichen.openapi.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

/**
 * 开放平台应用：sys_open_app 为全局表，tenant_id 表示应用归属租户
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("sys_open_app")
public class SysOpenApp extends BaseEntity {
    private String name;
    private String appKey;
    private String appSecretCipher;
    /** 逗号分隔，例如 base:read,inventory:read */
    private String scopes;
    private LocalDateTime lastAccessTime;
}
