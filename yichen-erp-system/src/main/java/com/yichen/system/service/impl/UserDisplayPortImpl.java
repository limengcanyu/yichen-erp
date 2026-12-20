package com.yichen.system.service.impl;

import com.yichen.common.spi.UserDisplayPort;
import com.yichen.system.entity.SysUser;
import com.yichen.system.mapper.SysUserMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * 用户显示名（M30）：姓名优先，没填真名就退回登录名。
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

    private String label(SysUser user) {
        return user.getRealName() != null && !user.getRealName().isBlank()
                ? user.getRealName() : user.getUsername();
    }
}
