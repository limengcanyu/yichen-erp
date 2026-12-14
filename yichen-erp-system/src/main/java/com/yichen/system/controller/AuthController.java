package com.yichen.system.controller;

import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.Result;
import com.yichen.framework.config.JwtUtil;
import com.yichen.system.dto.LoginRequest;
import com.yichen.system.dto.LoginResponse;
import com.yichen.system.entity.SysUser;
import com.yichen.system.service.SysPermissionService;
import com.yichen.system.service.SysUserService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 认证接口
 */
@RestController
@RequestMapping("/api/v1/auth")
@RequiredArgsConstructor
public class AuthController {

    private final SysUserService userService;
    private final SysPermissionService permissionService;
    private final PasswordEncoder passwordEncoder;
    private final JwtUtil jwtUtil;

    @PostMapping("/login")
    public Result<LoginResponse> login(@Valid @RequestBody LoginRequest request) {
        SysUser user = userService.getByUsername(request.getUsername());
        if (user == null) {
            throw new BusinessException(ErrorCode.USER_NOT_FOUND);
        }
        if (!passwordEncoder.matches(request.getPassword(), user.getPassword())) {
            throw new BusinessException(ErrorCode.PASSWORD_ERROR);
        }

        // 权限码写入 JWT，供 @PreAuthorize 方法级校验
        java.util.List<String> perms = permissionService.getUserPermissionCodes(user.getId());
        String token = jwtUtil.generateToken(user.getId(), user.getUsername(), user.getTenantId(), perms);
        return Result.ok(new LoginResponse(
                token, user.getId(), user.getUsername(), user.getRealName(), user.getTenantId()));
    }

    /** 当前登录用户信息 + 角色与权限（前端菜单/按钮控制用） */
    @GetMapping("/me")
    public Result<Map<String, Object>> me() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof Long userId)) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        SysUser user = userService.getById(userId);
        if (user == null) {
            throw new BusinessException(ErrorCode.USER_NOT_FOUND);
        }
        Map<String, Object> result = new HashMap<>();
        result.put("userId", user.getId());
        result.put("username", user.getUsername());
        result.put("realName", user.getRealName());
        result.put("tenantId", user.getTenantId());
        result.put("roleIds", permissionService.getUserRoleIds(userId));
        result.put("permissionCodes", permissionService.getUserPermissionCodes(userId));
        return Result.ok(result);
    }
}
