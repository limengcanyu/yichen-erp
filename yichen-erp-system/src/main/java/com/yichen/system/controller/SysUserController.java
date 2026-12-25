package com.yichen.system.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.Result;
import com.yichen.system.dto.ResetPasswordRequest;
import com.yichen.system.dto.UserCreateRequest;
import com.yichen.system.dto.UserUpdateRequest;
import com.yichen.system.dto.UserView;
import com.yichen.system.service.SysUserService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 用户管理：分页筛选、新建、编辑（含角色）、启停、重置密码、删除。
 * 全部接口要求 sys:user 权限；返回结构不含密码。
 */
@RestController
@RequestMapping("/api/v1/system/users")
@RequiredArgsConstructor
public class SysUserController {

    private final SysUserService userService;

    @GetMapping
    @PreAuthorize("hasAuthority('sys:user')")
    public Result<IPage<UserView>> list(@RequestParam(defaultValue = "1") long pageNum,
                                        @RequestParam(defaultValue = "20") long pageSize,
                                        @RequestParam(required = false) String keyword,
                                        @RequestParam(required = false) String status) {
        return Result.ok(userService.pageUsers(pageNum, pageSize, keyword, status));
    }

    /**
     * 轻量用户选项（M84 业务员下拉）。
     *
     * <p><b>不要求 {@code sys:user}</b>：销售员要能选签单人、财务要能看账龄归属，
     * 但没有用户管理权限。返回体只有 id/账号/姓名/状态，不含手机号邮箱。
     * <p>路径字面量优先于 {@code /{id}}，不会被后者抢走。
     */
    @GetMapping("/options")
    public Result<java.util.List<com.yichen.system.dto.UserOptionView>> options(
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "200") int limit) {
        return Result.ok(userService.userOptions(keyword, Math.min(Math.max(limit, 1), 200)));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('sys:user')")
    public Result<UserView> get(@PathVariable Long id) {
        return Result.ok(userService.getUserView(id));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('sys:user')")
    public Result<UserView> create(@Valid @RequestBody UserCreateRequest request) {
        return Result.ok(userService.createUser(request));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('sys:user')")
    public Result<Void> update(@PathVariable Long id, @Valid @RequestBody UserUpdateRequest request) {
        userService.updateUser(id, request, currentUserId());
        return Result.ok();
    }

    /** 管理员重置指定用户密码 */
    @PutMapping("/{id}/password")
    @PreAuthorize("hasAuthority('sys:user')")
    public Result<Void> resetPassword(@PathVariable Long id, @Valid @RequestBody ResetPasswordRequest request) {
        userService.resetPassword(id, request.getNewPassword());
        return Result.ok();
    }

    /** 启用 / 停用 */
    @PutMapping("/{id}/status")
    @PreAuthorize("hasAuthority('sys:user')")
    public Result<Void> updateStatus(@PathVariable Long id, @RequestBody Map<String, String> body) {
        userService.updateStatus(id, body.get("status"), currentUserId());
        return Result.ok();
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('sys:user')")
    public Result<Void> delete(@PathVariable Long id) {
        userService.deleteUser(id, currentUserId());
        return Result.ok();
    }

    private Long currentUserId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof Long userId) {
            return userId;
        }
        throw new BusinessException(ErrorCode.UNAUTHORIZED);
    }
}
