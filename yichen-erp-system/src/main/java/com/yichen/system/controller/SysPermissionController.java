package com.yichen.system.controller;

import com.yichen.common.Result;
import com.yichen.system.entity.SysPermission;
import com.yichen.system.service.SysPermissionService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 权限/菜单
 */
@RestController
@RequestMapping("/api/v1/system/permissions")
@RequiredArgsConstructor
public class SysPermissionController {

    private final SysPermissionService permissionService;

    /** 全量权限树（角色分配权限用） */
    @GetMapping("/tree")
    @PreAuthorize("hasAnyAuthority('sys:role', 'sys:user')")
    public Result<List<SysPermission>> tree() {
        return Result.ok(permissionService.tree());
    }
}
