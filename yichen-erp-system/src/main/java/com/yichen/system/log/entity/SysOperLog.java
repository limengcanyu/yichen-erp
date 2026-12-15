package com.yichen.system.log.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 操作审计日志：只增不改，故意不继承 BaseEntity（没有更新、没有逻辑删除、没有乐观锁）。
 */
@Data
@TableName("sys_oper_log")
public class SysOperLog {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    @TableField(fill = FieldFill.INSERT)
    private Long tenantId;

    /** 操作人 ID；开放平台 HMAC 调用为空 */
    private Long userId;

    /** 操作人用户名；开放平台写 app:应用名 */
    private String username;

    /** URI 去掉 /api/v1 后的第一段，auth 归入 system */
    private String module;

    /** CREATE / UPDATE / DELETE / PATCH */
    private String action;

    private String httpMethod;

    private String uri;

    /** Controller#method */
    private String handler;

    /** 请求参数 JSON（已脱敏，截断 2000 字符） */
    private String requestParams;

    private Integer resultCode;

    private Boolean success;

    private String errorMsg;

    private String clientIp;

    private String userAgent;

    private Integer durationMs;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdTime;
}
