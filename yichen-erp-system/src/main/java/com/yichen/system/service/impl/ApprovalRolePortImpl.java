package com.yichen.system.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.common.spi.ApprovalRolePort;
import com.yichen.common.spi.RoleRef;
import com.yichen.system.entity.SysRole;
import com.yichen.system.entity.SysUserRole;
import com.yichen.system.mapper.SysRoleMapper;
import com.yichen.system.mapper.SysUserRoleMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.List;

/**
 * 审批流的角色只读视图（M30）：把 sys_role / sys_user_role 暴露给 workflow。
 *
 * <p>sys_role 与 sys_user_role 都在租户忽略清单里（全局表），这里不必手工拼 tenant_id。</p>
 */
@Service
@RequiredArgsConstructor
public class ApprovalRolePortImpl implements ApprovalRolePort {

    private final SysRoleMapper roleMapper;
    private final SysUserRoleMapper userRoleMapper;

    @Override
    public List<RoleRef> rolesOfUser(Long userId) {
        if (userId == null) {
            return Collections.emptyList();
        }
        List<Long> roleIds = userRoleMapper.selectList(Wrappers.<SysUserRole>lambdaQuery()
                        .eq(SysUserRole::getUserId, userId))
                .stream().map(SysUserRole::getRoleId).toList();
        if (roleIds.isEmpty()) {
            return Collections.emptyList();
        }
        return roleMapper.selectBatchIds(roleIds).stream()
                .map(r -> new RoleRef(r.getId(), r.getCode(), r.getName()))
                .toList();
    }

    @Override
    public RoleRef findById(Long roleId) {
        if (roleId == null) {
            return null;
        }
        SysRole role = roleMapper.selectById(roleId);
        return role == null ? null : new RoleRef(role.getId(), role.getCode(), role.getName());
    }

    @Override
    public List<RoleRef> findAll() {
        return roleMapper.selectList(Wrappers.<SysRole>lambdaQuery().orderByAsc(SysRole::getId))
                .stream()
                .map(r -> new RoleRef(r.getId(), r.getCode(), r.getName()))
                .toList();
    }
}
