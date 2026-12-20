package com.yichen.system.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.ApprovalRoleUsagePort;
import com.yichen.system.entity.SysRole;
import com.yichen.system.entity.SysRolePermission;
import com.yichen.system.mapper.SysRoleMapper;
import com.yichen.system.mapper.SysRolePermissionMapper;
import com.yichen.system.service.SysRoleService;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

@Service
@RequiredArgsConstructor
public class SysRoleServiceImpl extends ServiceImpl<SysRoleMapper, SysRole> implements SysRoleService {

    private final SysRolePermissionMapper rolePermissionMapper;
    /** 审批规则对角色的引用（M30）；workflow 未启用时按「无引用」放行 */
    private final ObjectProvider<ApprovalRoleUsagePort> approvalRoleUsagePort;

    @Override
    public List<Long> getPermissionIds(Long roleId) {
        return rolePermissionMapper.selectList(Wrappers.<SysRolePermission>lambdaQuery()
                        .eq(SysRolePermission::getRoleId, roleId))
                .stream().map(SysRolePermission::getPermissionId).toList();
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void assignPermissions(Long roleId, List<Long> permissionIds) {
        if (getById(roleId) == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "角色不存在");
        }
        rolePermissionMapper.delete(Wrappers.<SysRolePermission>lambdaQuery()
                .eq(SysRolePermission::getRoleId, roleId));
        if (permissionIds != null) {
            for (Long pid : permissionIds) {
                SysRolePermission rp = new SysRolePermission();
                rp.setRoleId(roleId);
                rp.setPermissionId(pid);
                rp.setCreatedTime(LocalDateTime.now());
                rolePermissionMapper.insert(rp);
            }
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void deleteRole(Long roleId) {
        if (roleId == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "角色 ID 不能为空");
        }
        ApprovalRoleUsagePort port = approvalRoleUsagePort.getIfAvailable();
        if (port != null && port.countRuleReference(roleId) > 0) {
            // 规则里存的是 roleId：角色删了规则还在，提交单据时会因「角色不存在」失败——删角色的代价会延后成「单据提交不了」
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "该角色仍是审批规则的审批人：" + port.describeRuleReference(roleId) + "，请先调整规则");
        }
        rolePermissionMapper.delete(Wrappers.<SysRolePermission>lambdaQuery()
                .eq(SysRolePermission::getRoleId, roleId));
        removeById(roleId);
    }
}
