package com.yichen.system.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.yichen.system.entity.SysRole;

public interface SysRoleService extends IService<SysRole> {

    /** 查询角色绑定的权限 ID 集合 */
    java.util.List<Long> getPermissionIds(Long roleId);

    /** 重新绑定角色的权限（全量覆盖） */
    void assignPermissions(Long roleId, java.util.List<Long> permissionIds);

    /** 删除角色；仍被审批规则当作某一级审批人时拒绝（M30） */
    void deleteRole(Long roleId);
}
