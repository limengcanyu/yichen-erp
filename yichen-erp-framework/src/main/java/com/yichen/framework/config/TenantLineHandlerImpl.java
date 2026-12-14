package com.yichen.framework.config;

import com.baomidou.mybatisplus.extension.plugins.handler.TenantLineHandler;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.LongValue;

import java.util.HashSet;
import java.util.Set;

/**
 * MyBatis-Plus 多租户处理器：自动为所有业务表拼接 tenant_id 条件
 */
public class TenantLineHandlerImpl implements TenantLineHandler {

    /** 不参与租户隔离的系统表（权限为全局定义，关联表按外键过滤） */
    private static final Set<String> IGNORE_TABLES = new HashSet<>() {{
        add("sys_tenant");
        add("sys_permission");
        add("sys_user_role");
        add("sys_role_permission");
        // 开放平台应用为全局表：先按 app_key 跨租户查应用，再显式设置应用归属租户
        add("sys_open_app");
    }};

    @Override
    public Expression getTenantId() {
        Long tenantId = TenantContext.getTenantId();
        return new LongValue(tenantId == null ? 0L : tenantId);
    }

    @Override
    public String getTenantIdColumn() {
        return "tenant_id";
    }

    @Override
    public boolean ignoreTable(String tableName) {
        return IGNORE_TABLES.contains(tableName);
    }
}
