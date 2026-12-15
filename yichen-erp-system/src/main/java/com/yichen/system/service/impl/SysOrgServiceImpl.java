package com.yichen.system.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.system.dto.OrgNode;
import com.yichen.system.entity.SysOrg;
import com.yichen.system.entity.SysUser;
import com.yichen.system.mapper.SysOrgMapper;
import com.yichen.system.mapper.SysUserMapper;
import com.yichen.system.service.SysOrgService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class SysOrgServiceImpl extends ServiceImpl<SysOrgMapper, SysOrg> implements SysOrgService {

    private static final String STATUS_ENABLED = "ENABLED";
    private static final String STATUS_DISABLED = "DISABLED";
    /** 防成环向上遍历的最大层数，防止脏数据导致死循环 */
    private static final int MAX_DEPTH = 100;

    private final SysUserMapper userMapper;

    @Override
    public List<OrgNode> tree() {
        List<SysOrg> all = list(Wrappers.<SysOrg>lambdaQuery()
                .orderByAsc(SysOrg::getSortNo)
                .orderByAsc(SysOrg::getId));
        Map<Long, OrgNode> nodeMap = new LinkedHashMap<>();
        for (SysOrg org : all) {
            nodeMap.put(org.getId(), OrgNode.of(org));
        }
        List<OrgNode> roots = new ArrayList<>();
        for (OrgNode node : nodeMap.values()) {
            OrgNode parent = node.getParentId() == null ? null : nodeMap.get(node.getParentId());
            if (parent == null) {
                // 父节点被删或跨租户悬空时，当作根节点展示，避免节点凭空消失
                roots.add(node);
            } else {
                parent.getChildren().add(node);
            }
        }
        return roots;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public SysOrg createOrg(SysOrg org) {
        String name = requireName(org.getName());
        String code = trim(org.getCode());
        assertCodeUnique(code, null, null);
        SysOrg parent = requireParent(org.getParentId());

        SysOrg entity = new SysOrg();
        entity.setName(name);
        entity.setCode(code);
        entity.setParentId(parent == null ? null : parent.getId());
        entity.setSortNo(org.getSortNo() == null ? 0 : org.getSortNo());
        entity.setStatus(normalizeStatus(org.getStatus(), STATUS_ENABLED));
        entity.setRemark(trim(org.getRemark()));
        save(entity);
        return entity;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public SysOrg updateOrg(Long id, SysOrg org) {
        SysOrg existing = requireOrg(id);
        String name = requireName(org.getName());
        String code = trim(org.getCode());
        assertCodeUnique(code, existing.getTenantId(), id);
        SysOrg parent = requireParent(org.getParentId());
        assertNoCycle(id, parent);

        SysOrg patch = new SysOrg();
        patch.setId(id);
        patch.setName(name);
        patch.setCode(code);
        patch.setParentId(parent == null ? null : parent.getId());
        if (org.getSortNo() != null) {
            patch.setSortNo(org.getSortNo());
        }
        patch.setStatus(normalizeStatus(org.getStatus(), existing.getStatus()));
        if (org.getRemark() != null) {
            patch.setRemark(org.getRemark().trim());
        }
        updateById(patch);
        // parentId / remark 允许被清空，而 updateById 会跳过 null 字段，这里显式 set 一次收口
        lambdaUpdate().eq(SysOrg::getId, id)
                .set(SysOrg::getParentId, parent == null ? null : parent.getId())
                .set(org.getRemark() != null, SysOrg::getRemark, trim(org.getRemark()))
                .update();
        return getById(id);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void deleteOrg(Long id) {
        requireOrg(id);
        long childCount = count(Wrappers.<SysOrg>lambdaQuery().eq(SysOrg::getParentId, id));
        if (childCount > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "存在 " + childCount + " 个下级组织，请先删除下级");
        }
        Long userCount = userMapper.selectCount(Wrappers.<SysUser>lambdaQuery().eq(SysUser::getOrgId, id));
        if (userCount != null && userCount > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "该组织下仍有 " + userCount + " 个用户，请先调整归属");
        }
        removeById(id);
    }

    /** 编辑父节点时防成环：从新父节点向上走，遇到自身即环形 */
    private void assertNoCycle(Long id, SysOrg nextParent) {
        SysOrg cursor = nextParent;
        int depth = 0;
        while (cursor != null && depth++ < MAX_DEPTH) {
            if (id.equals(cursor.getId())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "不能把组织挂到自己的下级节点上");
            }
            cursor = cursor.getParentId() == null ? null : getById(cursor.getParentId());
        }
    }

    private SysOrg requireOrg(Long id) {
        SysOrg org = id == null ? null : getById(id);
        if (org == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "组织不存在");
        }
        return org;
    }

    private SysOrg requireParent(Long parentId) {
        if (parentId == null) {
            return null;
        }
        SysOrg parent = getById(parentId);
        if (parent == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "上级组织不存在");
        }
        return parent;
    }

    private String requireName(String name) {
        String trimmed = trim(name);
        if (trimmed == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "组织名称不能为空");
        }
        if (trimmed.length() > 128) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "组织名称不能超过 128 个字符");
        }
        return trimmed;
    }

    private void assertCodeUnique(String code, Long tenantId, Long excludeId) {
        if (code == null) {
            return;
        }
        if (code.length() > 64) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "组织编码不能超过 64 个字符");
        }
        var wrapper = Wrappers.<SysOrg>lambdaQuery().eq(SysOrg::getCode, code);
        if (excludeId != null) {
            wrapper.ne(SysOrg::getId, excludeId);
        }
        if (tenantId != null) {
            wrapper.eq(SysOrg::getTenantId, tenantId);
        }
        if (count(wrapper) > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "组织编码已存在");
        }
    }

    private String normalizeStatus(String status, String fallback) {
        if (status == null || status.isBlank()) {
            return fallback == null ? STATUS_ENABLED : fallback;
        }
        String normalized = status.trim().toUpperCase();
        if (!STATUS_ENABLED.equals(normalized) && !STATUS_DISABLED.equals(normalized)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "状态只能是 ENABLED 或 DISABLED");
        }
        return normalized;
    }

    private String trim(String value) {
        return value == null ? null : (value.isBlank() ? null : value.trim());
    }
}
