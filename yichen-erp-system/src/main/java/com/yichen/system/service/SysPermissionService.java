package com.yichen.system.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.yichen.system.entity.SysPermission;

import java.util.List;

public interface SysPermissionService extends IService<SysPermission> {

    /** 全量权限树 */
    List<SysPermission> tree();

    /** 查询某用户的角色 ID 集合 */
    List<Long> getUserRoleIds(Long userId);

    /** 查询某用户的权限编码集合（按角色聚合） */
    List<String> getUserPermissionCodes(Long userId);

    /** 重新绑定用户的角色（全量覆盖） */
    void assignUserRoles(Long userId, List<Long> roleIds);
}
