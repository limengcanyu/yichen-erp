package com.yichen.system.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.spi.UserDisplayPort;
import com.yichen.system.entity.SysUser;
import com.yichen.system.mapper.SysUserMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 用户显示名（M30）：姓名优先，没填真名就退回登录名。
 *
 * <p>M84 加了 {@link #load} 与 {@link #searchIds}：账龄表按业务员分组要姓名<b>和</b>状态
 * （停用的业务员历史账仍要算、但要能标出来），关键字过滤要在 sys_user 里搜而不是往来单位。
 */
@Service
@RequiredArgsConstructor
public class UserDisplayPortImpl implements UserDisplayPort {

    private final SysUserMapper userMapper;

    @Override
    public Map<Long, String> displayNames(Collection<Long> userIds) {
        Map<Long, String> result = new HashMap<>();
        if (userIds == null || userIds.isEmpty()) {
            return result;
        }
        // Set 去重：待办列表里同一审批人会出现多次
        Set<Long> ids = new HashSet<>(userIds);
        ids.remove(null);
        if (ids.isEmpty()) {
            return result;
        }
        for (SysUser user : userMapper.selectBatchIds(ids)) {
            result.put(user.getId(), label(user));
        }
        return result;
    }

    @Override
    public String displayName(Long userId) {
        if (userId == null) {
            return null;
        }
        SysUser user = userMapper.selectById(userId);
        return user == null ? null : label(user);
    }

    @Override
    public Map<Long, UserRef> load(Collection<Long> userIds) {
        Map<Long, UserRef> result = new HashMap<>();
        if (userIds == null || userIds.isEmpty()) {
            return result;
        }
        Set<Long> ids = new HashSet<>(userIds);
        ids.remove(null);
        if (ids.isEmpty()) {
            return result;
        }
        for (SysUser user : userMapper.selectBatchIds(ids)) {
            result.put(user.getId(), new UserRef(user.getId(), user.getUsername(), user.getRealName(), user.getStatus()));
        }
        return result;
    }

    /**
     * {@code ILIKE} 的占位符走 JDBC 绑定，PostgreSQL 无法从 {@code ?} 推断类型（坑 123），
     * 所以显式 {@code CAST(... AS VARCHAR)}，而不是靠 {@code jdbcType} 提示
     * （{@code LambdaQueryWrapper.apply} 的 {@code {0}} 不支持 jdbcType 写法）。
     */
    @Override
    public List<Long> searchIds(String keyword, int limit) {
        if (!StringUtils.hasText(keyword)) {
            return List.of();
        }
        String kw = keyword.trim();
        LambdaQueryWrapper<SysUser> w = new LambdaQueryWrapper<SysUser>()
                .select(SysUser::getId)
                .apply("(username ILIKE CONCAT('%', CAST({0} AS VARCHAR), '%')"
                        + " OR real_name ILIKE CONCAT('%', CAST({0} AS VARCHAR), '%'))", kw)
                .orderByAsc(SysUser::getId)
                .last("LIMIT " + Math.max(1, limit));
        return userMapper.selectList(w).stream().map(SysUser::getId).toList();
    }

    /**
     * 按登录名精确批量取 id（M93）：导入「归属业务员」列翻译用。
     *
     * <p>走 {@code IN} 一次查完，不做模糊匹配；逻辑删除的登录名 {@code selectList} 已经滤掉，
     * 所以结果里没有就代表「不存在」。{@code username} 上有唯一索引，不需要去重兜底。
     */
    @Override
    public Map<String, Long> idsByUsernames(Collection<String> usernames) {
        Map<String, Long> result = new HashMap<>();
        if (usernames == null || usernames.isEmpty()) {
            return result;
        }
        Set<String> names = new HashSet<>(usernames);
        names.remove(null);
        names.removeIf(name -> !StringUtils.hasText(name));
        if (names.isEmpty()) {
            return result;
        }
        LambdaQueryWrapper<SysUser> w = new LambdaQueryWrapper<SysUser>()
                .select(SysUser::getId, SysUser::getUsername)
                .in(SysUser::getUsername, names);
        for (SysUser user : userMapper.selectList(w)) {
            result.put(user.getUsername(), user.getId());
        }
        return result;
    }

    private String label(SysUser user) {
        return user.getRealName() != null && !user.getRealName().isBlank()
                ? user.getRealName() : user.getUsername();
    }
}
