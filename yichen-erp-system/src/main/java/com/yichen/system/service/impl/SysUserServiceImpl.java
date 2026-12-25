package com.yichen.system.service.impl;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.plugins.InterceptorIgnoreHelper;
import com.baomidou.mybatisplus.core.plugins.IgnoreStrategy;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.framework.config.TenantContext;
import com.yichen.system.dto.UserCreateRequest;
import com.yichen.system.dto.UserUpdateRequest;
import com.yichen.system.dto.UserOptionView;
import com.yichen.system.dto.UserView;
import com.yichen.system.entity.SysRole;
import com.yichen.system.entity.SysUser;
import com.yichen.system.entity.SysUserRole;
import com.yichen.system.mapper.SysRoleMapper;
import com.yichen.system.mapper.SysUserMapper;
import com.yichen.system.mapper.SysUserRoleMapper;
import com.yichen.system.service.SysPermissionService;
import com.yichen.system.service.SysUserService;
import com.yichen.system.util.PasswordPolicy;
import lombok.RequiredArgsConstructor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class SysUserServiceImpl extends ServiceImpl<SysUserMapper, SysUser> implements SysUserService {

    private static final String STATUS_ENABLED = "ENABLED";
    private static final String STATUS_DISABLED = "DISABLED";
    private static final String BUILTIN_ADMIN = "admin";
    private static final Long ADMIN_ROLE_ID = 1L;

    private final PasswordEncoder passwordEncoder;
    private final SysPermissionService permissionService;
    private final SysUserRoleMapper userRoleMapper;
    private final SysRoleMapper roleMapper;

    @Override
    public SysUser getByUsername(String username) {
        // 登录时无租户上下文，临时忽略租户拦截查询用户
        IgnoreStrategy ignore = IgnoreStrategy.builder().tenantLine(true).build();
        InterceptorIgnoreHelper.handle(ignore);
        try {
            return baseMapper.selectByUsername(username);
        } finally {
            InterceptorIgnoreHelper.clearIgnoreStrategy();
        }
    }

    @Override
    public IPage<UserView> pageUsers(long pageNum, long pageSize, String keyword, String status) {
        var query = Wrappers.<SysUser>lambdaQuery();
        if (StringUtils.hasText(keyword)) {
            String kw = keyword.trim();
            query.and(w -> w.like(SysUser::getUsername, kw)
                    .or().like(SysUser::getRealName, kw)
                    .or().like(SysUser::getMobile, kw));
        }
        if (StringUtils.hasText(status)) {
            query.eq(SysUser::getStatus, status.trim());
        }
        query.orderByDesc(SysUser::getCreatedTime);
        Page<SysUser> page = page(new Page<>(pageNum, pageSize), query);

        List<Long> userIds = page.getRecords().stream().map(SysUser::getId).toList();
        Map<Long, List<Long>> roleIdMap = loadUserRoleIds(userIds);
        Map<Long, String> roleNameMap = loadRoleNames(roleIdMap.values().stream().flatMap(List::stream).toList());

        Page<UserView> result = new Page<>(page.getCurrent(), page.getSize(), page.getTotal());
        List<UserView> views = new ArrayList<>();
        for (SysUser user : page.getRecords()) {
            views.add(toView(user, roleIdMap.getOrDefault(user.getId(), List.of()), roleNameMap));
        }
        result.setRecords(views);
        return result;
    }

    @Override
    public List<UserOptionView> userOptions(String keyword, int limit) {
        var query = Wrappers.<SysUser>lambdaQuery()
                .select(SysUser::getId, SysUser::getUsername, SysUser::getRealName, SysUser::getStatus);
        if (StringUtils.hasText(keyword)) {
            String kw = keyword.trim();
            query.and(w -> w.like(SysUser::getUsername, kw).or().like(SysUser::getRealName, kw));
        }
        // 停用的也返回：历史账期里停用业务员的单还要能显示归谁（账龄侧另有状态标记）
        query.orderByAsc(SysUser::getId).last("LIMIT " + Math.max(1, limit));
        return list(query).stream()
                .map(u -> new UserOptionView(u.getId(), u.getUsername(), u.getRealName(), u.getStatus()))
                .toList();
    }

    @Override
    public UserView getUserView(Long id) {
        SysUser user = requireUser(id);
        List<Long> roleIds = loadUserRoleIds(List.of(id)).getOrDefault(id, List.of());
        Map<Long, String> roleNameMap = loadRoleNames(roleIds);
        return toView(user, roleIds, roleNameMap);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public UserView createUser(UserCreateRequest request) {
        String username = request.getUsername().trim();
        if (getByUsername(username) != null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "用户名已存在");
        }
        PasswordPolicy.requireStrong(request.getPassword());
        List<Long> roleIds = normalizeRoleIds(request.getRoleIds(), true);

        SysUser user = new SysUser();
        user.setUsername(username);
        user.setPassword(passwordEncoder.encode(request.getPassword()));
        user.setRealName(trim(request.getRealName()));
        user.setMobile(trim(request.getMobile()));
        user.setEmail(trim(request.getEmail()));
        user.setOrgId(request.getOrgId());
        user.setStatus(normalizeStatus(request.getStatus(), STATUS_ENABLED));
        user.setRemark(trim(request.getRemark()));
        Long tenantId = TenantContext.getTenantId();
        user.setTenantId(tenantId == null ? 1L : tenantId);
        user.setDeleted(false);
        user.setVersion(0);
        save(user);

        permissionService.assignUserRoles(user.getId(), roleIds);

        Map<Long, String> roleNameMap = loadRoleNames(roleIds);
        return toView(user, roleIds, roleNameMap);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void updateUser(Long id, UserUpdateRequest request, Long operatorId) {
        SysUser existing = requireUser(id);

        String nextStatus = request.getStatus() == null ? null : normalizeStatus(request.getStatus(), null);
        if (STATUS_DISABLED.equals(nextStatus) && !STATUS_DISABLED.equals(existing.getStatus())) {
            assertCanDisable(existing, operatorId);
        }
        List<Long> roleIds = request.getRoleIds() == null ? null : normalizeRoleIds(request.getRoleIds(), false);
        if (roleIds != null && BUILTIN_ADMIN.equals(existing.getUsername()) && !roleIds.contains(ADMIN_ROLE_ID)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "内置管理员账号必须保留超级管理员角色");
        }

        SysUser patch = new SysUser();
        patch.setId(id);
        if (request.getRealName() != null) {
            patch.setRealName(request.getRealName().trim());
        }
        if (request.getMobile() != null) {
            patch.setMobile(request.getMobile().trim());
        }
        if (request.getEmail() != null) {
            patch.setEmail(request.getEmail().trim());
        }
        if (request.getOrgId() != null) {
            patch.setOrgId(request.getOrgId());
        }
        if (nextStatus != null) {
            patch.setStatus(nextStatus);
        }
        if (request.getRemark() != null) {
            patch.setRemark(request.getRemark().trim());
        }
        updateById(patch);

        if (roleIds != null) {
            permissionService.assignUserRoles(id, roleIds);
        }
    }

    @Override
    public void resetPassword(Long id, String newPassword) {
        requireUser(id);
        PasswordPolicy.requireStrong(newPassword);
        SysUser patch = new SysUser();
        patch.setId(id);
        patch.setPassword(passwordEncoder.encode(newPassword));
        // NOT_NULL 更新策略：只写 password 列，不覆盖偏好与其它资料
        updateById(patch);
    }

    @Override
    public void updateStatus(Long id, String status, Long operatorId) {
        String next = normalizeStatus(status, null);
        if (next == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "用户状态不能为空");
        }
        SysUser user = requireUser(id);
        if (STATUS_DISABLED.equals(next)) {
            assertCanDisable(user, operatorId);
        }
        SysUser patch = new SysUser();
        patch.setId(id);
        patch.setStatus(next);
        updateById(patch);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void deleteUser(Long id, Long operatorId) {
        SysUser user = requireUser(id);
        if (BUILTIN_ADMIN.equals(user.getUsername())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "内置管理员账号不允许删除");
        }
        if (Objects.equals(user.getId(), operatorId)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "不能删除当前登录账号");
        }
        userRoleMapper.delete(Wrappers.<SysUserRole>lambdaQuery().eq(SysUserRole::getUserId, id));
        removeById(id);
    }

    private SysUser requireUser(Long id) {
        SysUser user = getById(id);
        if (user == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "用户不存在");
        }
        return user;
    }

    private void assertCanDisable(SysUser user, Long operatorId) {
        if (BUILTIN_ADMIN.equals(user.getUsername())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "内置管理员账号不允许停用");
        }
        if (Objects.equals(user.getId(), operatorId)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "不能停用当前登录账号");
        }
    }

    private static String normalizeStatus(String status, String defaultValue) {
        if (!StringUtils.hasText(status)) {
            return defaultValue;
        }
        String s = status.trim().toUpperCase();
        if (!STATUS_ENABLED.equals(s) && !STATUS_DISABLED.equals(s)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "用户状态不合法");
        }
        return s;
    }

    /**
     * 角色 ID 去重并校验存在性（按当前租户范围）。
     * allowNull 为 true 时 null 视为空列表（新建用户不传角色）。
     */
    private List<Long> normalizeRoleIds(List<Long> roleIds, boolean allowNull) {
        if (roleIds == null) {
            return allowNull ? List.of() : null;
        }
        List<Long> distinct = roleIds.stream().filter(Objects::nonNull).distinct().toList();
        if (distinct.isEmpty()) {
            return List.of();
        }
        List<SysRole> roles = roleMapper.selectBatchIds(distinct);
        Set<Long> validIds = new HashSet<>();
        for (SysRole r : roles) {
            validIds.add(r.getId());
        }
        if (validIds.size() != distinct.size()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "存在无效的角色");
        }
        return distinct;
    }

    private Map<Long, List<Long>> loadUserRoleIds(List<Long> userIds) {
        Map<Long, List<Long>> map = new HashMap<>();
        if (userIds.isEmpty()) {
            return map;
        }
        List<SysUserRole> relations = userRoleMapper.selectList(
                Wrappers.<SysUserRole>lambdaQuery().in(SysUserRole::getUserId, userIds));
        for (SysUserRole ur : relations) {
            map.computeIfAbsent(ur.getUserId(), k -> new ArrayList<>()).add(ur.getRoleId());
        }
        return map;
    }

    private Map<Long, String> loadRoleNames(List<Long> roleIds) {
        Map<Long, String> map = new HashMap<>();
        List<Long> distinct = roleIds.stream().filter(Objects::nonNull).distinct().toList();
        if (distinct.isEmpty()) {
            return map;
        }
        for (SysRole role : roleMapper.selectBatchIds(distinct)) {
            map.put(role.getId(), role.getName());
        }
        return map;
    }

    private static UserView toView(SysUser user, List<Long> roleIds, Map<Long, String> roleNameMap) {
        UserView view = new UserView();
        view.setId(user.getId());
        view.setUsername(user.getUsername());
        view.setRealName(user.getRealName());
        view.setMobile(user.getMobile());
        view.setEmail(user.getEmail());
        view.setOrgId(user.getOrgId());
        view.setStatus(user.getStatus());
        view.setRemark(user.getRemark());
        view.setCreatedTime(user.getCreatedTime());
        view.setUpdatedTime(user.getUpdatedTime());
        view.setRoleIds(roleIds);
        view.setRoleNames(roleIds.stream()
                .map(roleNameMap::get)
                .filter(Objects::nonNull)
                .toList());
        return view;
    }

    private static String trim(String value) {
        return value == null ? null : value.trim();
    }
}
