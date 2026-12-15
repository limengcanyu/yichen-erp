package com.yichen.system.log.aspect;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.Result;
import com.yichen.framework.config.TenantContext;
import com.yichen.system.log.entity.SysOperLog;
import com.yichen.system.log.service.SysOperLogService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.multipart.MultipartFile;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 写操作审计：所有控制器上的 POST/PUT/DELETE/PATCH 自动留痕。
 *
 * 设计要点：
 * 1. 切在控制器层 —— 业务事务已提交，日志用独立事务（REQUIRES_NEW 语义由 service 的 save 承担），
 *    业务回滚不会把日志带走，业务失败也能留下"谁在什么时候失败地做了什么"；
 * 2. 旁路能力：任何记录异常只 WARN，绝不改变业务返回；
 * 3. 密码/密钥类参数一律脱敏后再截断，绝不把明文落库。
 */
@Slf4j
@Aspect
@Component
@RequiredArgsConstructor
public class OperLogAspect {

    private static final Pattern SENSITIVE = Pattern.compile(
            "(?i)(\"(?:password|pwd|oldPassword|newPassword|appSecret|app_secret|secret|token|authorization)\"\\s*:\\s*\")[^\"]*(\")");

    private static final int MAX_PARAM_LENGTH = 2000;
    private static final int MAX_UA_LENGTH = 255;
    private static final int MAX_HANDLER_LENGTH = 128;
    private static final int MAX_URI_LENGTH = 255;

    private final SysOperLogService operLogService;
    private final ObjectMapper objectMapper;

    @Around("execution(* com.yichen..controller..*.*(..)) && ("
            + "@annotation(org.springframework.web.bind.annotation.PostMapping) || "
            + "@annotation(org.springframework.web.bind.annotation.PutMapping) || "
            + "@annotation(org.springframework.web.bind.annotation.DeleteMapping) || "
            + "@annotation(org.springframework.web.bind.annotation.PatchMapping))")
    public Object around(ProceedingJoinPoint pjp) throws Throwable {
        ServletRequestAttributes attributes =
                (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        if (attributes == null) {
            return pjp.proceed();
        }
        HttpServletRequest request = attributes.getRequest();
        long start = System.currentTimeMillis();
        SysOperLog entry = newEntry(request, pjp);

        try {
            Object result = pjp.proceed();
            entry.setSuccess(true);
            if (result instanceof Result<?> body) {
                entry.setResultCode(body.getCode());
                if (body.getCode() != 0) {
                    entry.setSuccess(false);
                    entry.setErrorMsg(truncate(body.getMessage(), 1000));
                }
            }
            return result;
        } catch (Throwable t) {
            entry.setSuccess(false);
            if (t instanceof BusinessException business) {
                entry.setResultCode(business.getCode());
            }
            entry.setErrorMsg(truncate(t.getMessage(), 1000));
            throw t;
        } finally {
            entry.setDurationMs((int) (System.currentTimeMillis() - start));
            // 租户与操作人必须在业务执行之后再取：登录接口就是在方法体内才把租户写进上下文
            fillTenant(entry);
            fillOperator(entry, pjp.getArgs());
            operLogService.recordQuietly(entry);
        }
    }

    private SysOperLog newEntry(HttpServletRequest request, ProceedingJoinPoint pjp) {
        SysOperLog entry = new SysOperLog();
        entry.setHttpMethod(request.getMethod());
        entry.setUri(truncate(request.getRequestURI(), MAX_URI_LENGTH));
        entry.setModule(moduleOf(request.getRequestURI()));
        entry.setAction(actionOf(request.getMethod()));
        entry.setHandler(truncate(pjp.getSignature().getDeclaringType().getSimpleName()
                + "#" + pjp.getSignature().getName(), MAX_HANDLER_LENGTH));
        entry.setRequestParams(maskedParams(pjp.getArgs()));
        entry.setClientIp(clientIp(request));
        entry.setUserAgent(truncate(request.getHeader("User-Agent"), MAX_UA_LENGTH));
        entry.setCreatedTime(LocalDateTime.now());
        return entry;
    }

    /** 未认证请求（未知用户名登录、被拦的匿名写操作）没有租户，用 0 作系统级哨兵，避免丢日志 */
    private void fillTenant(SysOperLog entry) {
        Long tenantId = TenantContext.getTenantId();
        entry.setTenantId(tenantId == null ? 0L : tenantId);
    }

    /** 操作人：JWT 用户取 userId + username（username 由过滤器放进 details），开放平台取 appKey */
    private void fillOperator(SysOperLog entry, Object[] args) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null) {
            if (auth.getPrincipal() instanceof Long userId) {
                entry.setUserId(userId);
                entry.setUsername(auth.getDetails() instanceof String name ? name : null);
                return;
            }
            if (!"anonymousUser".equals(auth.getName())) {
                // HMAC 开放接口：principal 是 appKey，没有 userId
                entry.setUsername("open:" + auth.getName());
                return;
            }
        }
        // 登录接口还没有安全上下文，用户名只能从请求体里取（否则审计里只剩一个匿名写操作）
        String fromBody = usernameFromArgs(args);
        if (fromBody != null) {
            entry.setUsername(fromBody);
        }
    }

    private String usernameFromArgs(Object[] args) {
        if (args == null) {
            return null;
        }
        for (Object arg : args) {
            if (arg == null) {
                continue;
            }
            try {
                var method = arg.getClass().getMethod("getUsername");
                Object value = method.invoke(arg);
                if (value instanceof String name && !name.isBlank()) {
                    return name;
                }
            } catch (NoSuchMethodException ignored) {
                // 大多数请求体没有 username 字段，正常跳过
            } catch (Exception ignored) {
                // 反射失败不影响审计主流程
            }
        }
        return null;
    }

    private String moduleOf(String uri) {
        String path = uri == null ? "" : uri;
        int idx = path.indexOf("/api/v1/");
        String rest = idx >= 0 ? path.substring(idx + "/api/v1/".length()) : path;
        int slash = rest.indexOf('/');
        String module = slash > 0 ? rest.substring(0, slash) : rest;
        return "auth".equals(module) ? "system" : module;
    }

    private String actionOf(String method) {
        return switch (method == null ? "" : method.toUpperCase()) {
            case "POST" -> "CREATE";
            case "PUT" -> "UPDATE";
            case "DELETE" -> "DELETE";
            case "PATCH" -> "PATCH";
            default -> method;
        };
    }

    private String maskedParams(Object[] args) {
        if (args == null || args.length == 0) {
            return null;
        }
        List<Object> serializable = new ArrayList<>();
        for (Object arg : args) {
            if (arg == null || arg instanceof MultipartFile || arg instanceof jakarta.servlet.ServletRequest
                    || arg instanceof jakarta.servlet.ServletResponse || arg instanceof org.springframework.validation.BindingResult) {
                continue;
            }
            serializable.add(arg);
        }
        if (serializable.isEmpty()) {
            return null;
        }
        try {
            String json = serializable.size() == 1
                    ? objectMapper.writeValueAsString(serializable.get(0))
                    : objectMapper.writeValueAsString(serializable);
            return truncate(SENSITIVE.matcher(json).replaceAll("$1***$2"), MAX_PARAM_LENGTH);
        } catch (Exception e) {
            return "<参数序列化失败：" + e.getClass().getSimpleName() + ">";
        }
    }

    private String clientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (StringUtils.hasText(forwarded)) {
            int comma = forwarded.indexOf(',');
            return truncate(comma > 0 ? forwarded.substring(0, comma).trim() : forwarded.trim(), 64);
        }
        return truncate(request.getRemoteAddr(), 64);
    }

    private String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
