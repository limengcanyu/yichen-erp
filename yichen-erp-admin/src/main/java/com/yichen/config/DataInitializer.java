package com.yichen.config;

import com.baomidou.mybatisplus.core.plugins.InterceptorIgnoreHelper;
import com.baomidou.mybatisplus.core.plugins.IgnoreStrategy;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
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
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * 启动时初始化默认管理员账号（密码 admin123，BCrypt 动态加密），
 * 并确保 admin 绑定超级管理员角色（sys_role id=1，由 Flyway V2 种子数据创建）。
 * 查询忽略租户过滤：启动阶段没有租户上下文，属于跨租户的系统级操作。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DataInitializer implements ApplicationRunner {

    private final SysUserMapper userMapper;
    private final SysRoleMapper roleMapper;
    private final SysUserRoleMapper userRoleMapper;
    private final PasswordEncoder passwordEncoder;

    @Override
    public void run(ApplicationArguments args) {
        InterceptorIgnoreHelper.handle(IgnoreStrategy.builder().tenantLine(true).build());
        try {
            SysUser admin = userMapper.selectOne(
                    Wrappers.<SysUser>lambdaQuery().eq(SysUser::getUsername, "admin"));
            if (admin == null) {
                admin = new SysUser();
                admin.setTenantId(1L);
                admin.setUsername("admin");
                admin.setPassword(passwordEncoder.encode("admin123"));
                admin.setRealName("系统管理员");
                admin.setStatus("ENABLED");
                admin.setVersion(0);
                admin.setDeleted(false);
                userMapper.insert(admin);
                log.info("已创建默认管理员账号 admin（初始密码 admin123）");
            }
            ensureAdminRole(admin.getId());
        } finally {
            InterceptorIgnoreHelper.clearIgnoreStrategy();
        }
    }

    private void ensureAdminRole(Long userId) {
        Long count = userRoleMapper.selectCount(Wrappers.<SysUserRole>lambdaQuery()
                .eq(SysUserRole::getUserId, userId).eq(SysUserRole::getRoleId, 1L));
        if (count == 0) {
            SysRole adminRole = roleMapper.selectById(1L);
            if (adminRole == null) {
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
