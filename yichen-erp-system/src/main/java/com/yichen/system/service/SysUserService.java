package com.yichen.system.service;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.service.IService;
import com.yichen.system.dto.UserCreateRequest;
import com.yichen.system.dto.UserUpdateRequest;
import com.yichen.system.dto.UserView;
import com.yichen.system.entity.SysUser;

public interface SysUserService extends IService<SysUser> {

    /** 按用户名查询（用于登录） */
    SysUser getByUsername(String username);

    /** 用户管理分页：keyword 匹配用户名/姓名/手机号，status 精确筛选 */
    IPage<UserView> pageUsers(long pageNum, long pageSize, String keyword, String status);

    /**
     * 轻量用户选项（M84 业务员下拉）：上限 200，无分页。
     * <p>只返回 id / 账号 / 姓名 / 状态；{@code keyword} 匹配账号与真实姓名（不匹配手机号——
     * 这是给业务员选项用的，不是通讯录检索）。
     */
    java.util.List<com.yichen.system.dto.UserOptionView> userOptions(String keyword, int limit);

    /** 用户详情（含角色），不存在抛 NOT_FOUND */
    UserView getUserView(Long id);

    /** 新建用户并绑定初始角色 */
    UserView createUser(UserCreateRequest request);

    /** 编辑用户资料 / 状态 / 角色（operatorId 用于阻止停用自己） */
    void updateUser(Long id, UserUpdateRequest request, Long operatorId);

    /** 管理员重置密码（BCrypt 重编码，遵循统一密码强度规则） */
    void resetPassword(Long id, String newPassword);

    /** 启用 / 停用；内置 admin 与当前登录账号不可停用 */
    void updateStatus(Long id, String status, Long operatorId);

    /** 删除用户并清理角色关联；内置 admin 与当前登录账号不可删除 */
    void deleteUser(Long id, Long operatorId);
}
