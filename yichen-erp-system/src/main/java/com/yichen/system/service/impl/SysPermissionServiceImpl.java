package com.yichen.system.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.system.entity.SysPermission;
import com.yichen.system.entity.SysRolePermission;
import com.yichen.system.entity.SysUserRole;
import com.yichen.system.mapper.SysPermissionMapper;
import com.yichen.system.mapper.SysRolePermissionMapper;
import com.yichen.system.mapper.SysUserRoleMapper;
import com.yichen.system.service.SysPermissionService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

@Service
@RequiredArgsConstructor
public class SysPermissionServiceImpl extends ServiceImpl<SysPermissionMapper, SysPermission>
        implements SysPermissionService {

    private final SysUserRoleMapper userRoleMapper;
    private final SysRolePermissionMapper rolePermissionMapper;

    @Override
    public List<SysPermission> tree() {
        List<SysPermission> all = list(Wrappers.<SysPermission>lambdaQuery()
                .orderByAsc(SysPermission::getSortNo));
        return buildTree(all, 0L);
    }

    private List<SysPermission> buildTree(List<SysPermission> all, Long parentId) {
        List<SysPermission> result = new ArrayList<>();
        for (SysPermission p : all) {
            Long pid = p.getParentId() == null ? 0L : p.getParentId();
            if (pid.equals(parentId)) {
                p.setChildren(buildTree(all, p.getId()));
                result.add(p);
            }
        }
        result.sort(Comparator.comparing(p -> p.getSortNo() == null ? 0 : p.getSortNo()));
        return result;
    }

    @Override
    public List<Long> getUserRoleIds(Long userId) {
        return userRoleMapper.selectList(Wrappers.<SysUserRole>lambdaQuery()
                        .eq(SysUserRole::getUserId, userId))
                .stream().map(SysUserRole::getRoleId).toList();
    }

    @Override
    public List<String> getUserPermissionCodes(Long userId) {
        List<Long> roleIds = getUserRoleIds(userId);
        if (roleIds.isEmpty()) {
            return List.of();
        }
        List<Long> permIds = rolePermissionMapper.selectList(Wrappers.<SysRolePermission>lambdaQuery()
                        .in(SysRolePermission::getRoleId, roleIds))
                .stream().map(SysRolePermission::getPermissionId).distinct().toList();
        if (permIds.isEmpty()) {
            return List.of();
        }
        return list(Wrappers.<SysPermission>lambdaQuery().in(SysPermission::getId, permIds))
                .stream().map(SysPermission::getCode).toList();
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void assignUserRoles(Long userId, List<Long> roleIds) {
        userRoleMapper.delete(Wrappers.<SysUserRole>lambdaQuery().eq(SysUserRole::getUserId, userId));
        if (roleIds != null) {
            for (Long rid : roleIds) {
                SysUserRole ur = new SysUserRole();
                ur.setUserId(userId);
                ur.setRoleId(rid);
                ur.setCreatedTime(LocalDateTime.now());
                userRoleMapper.insert(ur);
            }
        }
    }
}
