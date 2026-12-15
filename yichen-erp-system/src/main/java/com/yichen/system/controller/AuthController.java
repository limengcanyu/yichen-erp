package com.yichen.system.controller;

import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.Result;
import com.yichen.framework.config.JwtUtil;
import com.yichen.system.dto.ChangePasswordRequest;
import com.yichen.system.dto.LoginRequest;
import com.yichen.system.dto.LoginResponse;
import com.yichen.system.dto.UserPreferenceRequest;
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
import java.util.Set;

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
            // 与密码错误返回同一错误，避免通过错误差异枚举用户名
            throw new BusinessException(ErrorCode.PASSWORD_ERROR);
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
        result.put("prefs", prefsOf(user));
        return Result.ok(result);
    }

    /**
     * 保存当前用户的界面偏好（配色 / 密度 / 圆角）。
     * 三项允许只传其一，null 表示保持不变。
     */
    @PutMapping("/preferences")
    public Result<Void> updatePreferences(@RequestBody UserPreferenceRequest request) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof Long userId)) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        SysUser patch = new SysUser();
        patch.setId(userId);
        if (request.getTheme() != null) {
            patch.setPrefTheme(requireOne(THEMES, request.getTheme(), "theme"));
        }
        if (request.getDensity() != null) {
            patch.setPrefDensity(requireOne(DENSITIES, request.getDensity(), "density"));
        }
        if (request.getRadius() != null) {
            patch.setPrefRadius(requireOne(RADII, request.getRadius(), "radius"));
        }
        if (patch.getPrefTheme() != null || patch.getPrefDensity() != null || patch.getPrefRadius() != null) {
            // 只更新非空字段（MyBatis-Plus 默认 NOT_NULL 策略），不会覆盖密码等其它列
            userService.updateById(patch);
        }
        return Result.ok();
    }

    /**
     * 修改当前账号密码：校验原密码 → 新密码复杂度 → 新旧不同 → BCrypt 重编码。
     */
    @PutMapping("/password")
    public Result<Void> changePassword(@Valid @RequestBody ChangePasswordRequest request) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof Long userId)) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        SysUser user = userService.getById(userId);
        if (user == null) {
            throw new BusinessException(ErrorCode.USER_NOT_FOUND);
        }
        if (!passwordEncoder.matches(request.getOldPassword(), user.getPassword())) {
            throw new BusinessException(ErrorCode.PASSWORD_ERROR, "原密码不正确");
        }
        if (passwordEncoder.matches(request.getNewPassword(), user.getPassword())) {
            throw new BusinessException(ErrorCode.SAME_PASSWORD);
        }
        if (!strongEnough(request.getNewPassword())) {
            throw new BusinessException(ErrorCode.WEAK_PASSWORD);
        }
        SysUser patch = new SysUser();
        patch.setId(userId);
        patch.setPassword(passwordEncoder.encode(request.getNewPassword()));
        // MyBatis-Plus 默认 NOT_NULL 策略，只更新密码列，不会覆盖偏好等其它字段
        userService.updateById(patch);
        return Result.ok();
    }

    /** 新密码需同时包含字母与数字（长度由 DTO 的 @Size 约束）。 */
    private static boolean strongEnough(String password) {
        boolean letter = false;
        boolean digit = false;
        for (char c : password.toCharArray()) {
            if (Character.isLetter(c)) {
                letter = true;
            } else if (Character.isDigit(c)) {
                digit = true;
            }
        }
        return letter && digit;
    }

    /** 主题白名单：与前端 store/theme.ts 保持一致，避免脏值写库 */
    private static final Set<String> THEMES =
            Set.of("forest", "indigo", "teal", "amber", "violet", "wine", "cyan", "dark");
    private static final Set<String> DENSITIES = Set.of("compact", "standard", "loose");
    private static final Set<String> RADII = Set.of("sharp", "standard", "round");

    private static String requireOne(Set<String> allowed, String value, String field) {
        if (!allowed.contains(value)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR.getCode(), "不支持的 " + field + " 取值: " + value);
        }
        return value;
    }

    private static Map<String, Object> prefsOf(SysUser user) {
        Map<String, Object> prefs = new HashMap<>();
        prefs.put("theme", user.getPrefTheme() == null ? "forest" : user.getPrefTheme());
        prefs.put("density", user.getPrefDensity() == null ? "standard" : user.getPrefDensity());
        prefs.put("radius", user.getPrefRadius() == null ? "standard" : user.getPrefRadius());
        return prefs;
    }
}
