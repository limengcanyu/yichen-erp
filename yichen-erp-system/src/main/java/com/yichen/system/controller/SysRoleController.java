package com.yichen.system.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.Result;
import com.yichen.system.entity.SysRole;
import com.yichen.system.service.SysPermissionService;
import com.yichen.system.service.SysRoleService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 角色管理
 */
@RestController
@RequestMapping("/api/v1/system/roles")
@RequiredArgsConstructor
public class SysRoleController {

    private final SysRoleService roleService;
    private final SysPermissionService permissionService;

    @GetMapping
    @PreAuthorize("hasAuthority('sys:role')")
    public Result<IPage<SysRole>> list(@RequestParam(defaultValue = "1") long pageNum,
                                       @RequestParam(defaultValue = "20") long pageSize) {
        return Result.ok(roleService.page(new Page<>(pageNum, pageSize)));
    }

    /** 全部角色（下拉选择用） */
    @GetMapping("/all")
    @PreAuthorize("hasAnyAuthority('sys:role', 'sys:user')")
    public Result<List<SysRole>> all() {
        return Result.ok(roleService.list());
    }

    @PostMapping
    @PreAuthorize("hasAuthority('sys:role')")
    public Result<SysRole> create(@RequestBody SysRole role) {
        if (role.getName() == null || role.getName().isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "角色名称不能为空");
        }
        if (role.getCode() == null || role.getCode().isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "角色编码不能为空");
        }
        long count = roleService.count(Wrappers.<SysRole>lambdaQuery()
                .eq(SysRole::getCode, role.getCode()));
        if (count > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "角色编码已存在");
        }
        role.setId(null);
        if (role.getStatus() == null) {
            role.setStatus("ENABLED");
        }
        roleService.save(role);
        return Result.ok(role);
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('sys:role')")
    public Result<Void> update(@PathVariable Long id, @RequestBody SysRole role) {
        role.setId(id);
        role.setCode(null); // 编码创建后不允许修改，防止权限错乱
        roleService.updateById(role);
        return Result.ok();
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('sys:role')")
    public Result<Void> delete(@PathVariable Long id) {
        if (id == 1L) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "内置超级管理员角色不允许删除");
        }
        roleService.deleteRole(id);
        return Result.ok();
    }

    /** 查询角色已绑定的权限 ID */
    @GetMapping("/{id}/permissionIds")
    @PreAuthorize("hasAuthority('sys:role')")
    public Result<List<Long>> permissionIds(@PathVariable Long id) {
        return Result.ok(roleService.getPermissionIds(id));
    }

    /** 给角色分配权限（全量覆盖） */
    @PutMapping("/{id}/permissions")
    @PreAuthorize("hasAuthority('sys:role')")
    public Result<Void> assignPermissions(@PathVariable Long id, @RequestBody Map<String, List<Long>> body) {
        roleService.assignPermissions(id, body.get("permissionIds"));
        return Result.ok();
    }

    /** 给用户分配角色（全量覆盖） */
    @PutMapping("/assign-user/{userId}")
    @PreAuthorize("hasAnyAuthority('sys:role', 'sys:user')")
    public Result<Void> assignUserRoles(@PathVariable Long userId, @RequestBody Map<String, List<Long>> body) {
        permissionService.assignUserRoles(userId, body.get("roleIds"));
        return Result.ok();
    }

    /** 查询用户已绑定的角色 ID */
    @GetMapping("/user/{userId}/roleIds")
    @PreAuthorize("hasAnyAuthority('sys:role', 'sys:user')")
    public Result<List<Long>> userRoleIds(@PathVariable Long userId) {
        return Result.ok(permissionService.getUserRoleIds(userId));
    }
}
