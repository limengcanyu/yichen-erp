package com.yichen.config;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.framework.config.TenantContext;
import com.yichen.system.entity.SysRole;
import com.yichen.system.entity.SysUser;
import com.yichen.system.entity.SysUserRole;
import com.yichen.system.mapper.SysRoleMapper;
import com.yichen.system.mapper.SysUserMapper;
import com.yichen.system.mapper.SysUserRoleMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * 启动引导（先于其他 ApplicationRunner 执行）：
 * 1. 设置默认租户上下文，使启动期的系统级查询（如默认管理员检测）落在正确的租户上；
 * 2. 确保 admin 绑定超级管理员角色（sys_role id=1，由 Flyway V2 种子数据创建）。
 */
@Slf4j
@Component
@Order(0)
@RequiredArgsConstructor
public class AdminBootstrapRunner implements ApplicationRunner {

    private final SysUserMapper userMapper;
    private final SysRoleMapper roleMapper;
    private final SysUserRoleMapper userRoleMapper;

    @Override
    public void run(ApplicationArguments args) {
        TenantContext.setTenantId(1L);
        try {
            SysUser admin = userMapper.selectOne(
                    Wrappers.<SysUser>lambdaQuery().eq(SysUser::getUsername, "admin"));
            if (admin != null) {
                ensureAdminRole(admin.getId());
            }
        } catch (Exception e) {
            log.warn("管理员角色引导跳过：{}", e.getMessage());
        }
    }

    private void ensureAdminRole(Long userId) {
        Long count = userRoleMapper.selectCount(Wrappers.<SysUserRole>lambdaQuery()
                .eq(SysUserRole::getUserId, userId).eq(SysUserRole::getRoleId, 1L));
        if (count == 0) {
            if (roleMapper.selectById(1L) == null) {
                SysRole role = new SysRole();
                role.setId(1L);
                role.setName("超级管理员");
                role.setCode("ADMIN");
                role.setStatus("ENABLED");
                role.setRemark("内置超级管理员角色");
                roleMapper.insert(role);
            }
            SysUserRole ur = new SysUserRole();
            ur.setUserId(userId);
            ur.setRoleId(1L);
            ur.setCreatedTime(LocalDateTime.now());
            userRoleMapper.insert(ur);
            log.info("已为 admin 绑定超级管理员角色");
        }
    }
}
