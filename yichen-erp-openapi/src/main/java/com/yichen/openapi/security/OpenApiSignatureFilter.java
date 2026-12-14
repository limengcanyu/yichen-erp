package com.yichen.openapi.security;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.common.Result;
import com.yichen.framework.config.TenantContext;
import com.yichen.openapi.entity.SysOpenApp;
import com.yichen.openapi.mapper.SysOpenAppMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * 开放平台签名认证：
 * 1. X-App-Key / X-Timestamp(ms) / X-Nonce / X-Signature
 * 2. 签名串 = METHOD\nPATH\nCANONICAL_QUERY\nTIMESTAMP\nNONCE\nSHA256(BODY)
 * 3. HMAC-SHA256(appSecret)，十六进制小写
 * 4. 时间窗 ±5 分钟；Redis nonce 10 分钟防重放；scope 转为 SCOPE_* 权限
 */
@Component
@RequiredArgsConstructor
public class OpenApiSignatureFilter extends OncePerRequestFilter {

    private static final String PREFIX = "/api/v1/open/";
    private static final long MAX_CLOCK_SKEW_MS = Duration.ofMinutes(5).toMillis();
    private static final Duration NONCE_TTL = Duration.ofMinutes(10);
    private static final Pattern NONCE_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{8,64}$");

    private final SysOpenAppMapper appMapper;
    private final OpenApiSecretCipher secretCipher;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith(PREFIX);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest originalRequest, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        CachedBodyRequest request = new CachedBodyRequest(originalRequest);
        String appKey = request.getHeader("X-App-Key");
        String timestamp = request.getHeader("X-Timestamp");
        String nonce = request.getHeader("X-Nonce");
        String signature = request.getHeader("X-Signature");
        if (!StringUtils.hasText(appKey) || !StringUtils.hasText(timestamp)
                || !StringUtils.hasText(nonce) || !StringUtils.hasText(signature)) {
            writeError(response, 401, "缺少开放平台签名头");
            return;
        }
        if (!NONCE_PATTERN.matcher(nonce).matches()) {
            writeError(response, 401, "nonce 格式不合法");
            return;
        }
        long ts;
        try {
            ts = Long.parseLong(timestamp);
        } catch (NumberFormatException e) {
            writeError(response, 401, "时间戳格式不合法");
            return;
        }
        if (Math.abs(System.currentTimeMillis() - ts) > MAX_CLOCK_SKEW_MS) {
            writeError(response, 401, "请求时间戳已过期");
            return;
        }

        SysOpenApp app;
        String secret;
        try {
            // sys_open_app 为全局表，不经过租户拦截
            app = appMapper.selectOne(new LambdaQueryWrapper<SysOpenApp>()
                    .eq(SysOpenApp::getAppKey, appKey)
                    .last("LIMIT 1"));
            if (app == null || !"ENABLED".equals(app.getStatus())) {
                writeError(response, 401, "应用不存在或已停用");
                return;
            }
            secret = secretCipher.decrypt(app.getAppSecretCipher());
        } catch (Exception e) {
            writeError(response, 401, "应用凭据无效");
            return;
        }

        String expected;
        String bodyHash;
        try {
            bodyHash = sha256Hex(request.getBody());
            String stringToSign = request.getMethod() + "\n"
                    + request.getRequestURI() + "\n"
                    + canonicalQuery(request) + "\n"
                    + timestamp + "\n"
                    + nonce + "\n"
                    + bodyHash;
            expected = hmacHex(secret, stringToSign);
        } catch (Exception e) {
            writeError(response, 401, "签名计算失败");
            return;
        }
        if (!MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                signature.toLowerCase().getBytes(StandardCharsets.UTF_8))) {
            writeError(response, 401, "签名不匹配");
            return;
        }

        try {
            Boolean first = redisTemplate.opsForValue()
                    .setIfAbsent("openapi:nonce:" + appKey + ":" + nonce, "1", NONCE_TTL);
            if (!Boolean.TRUE.equals(first)) {
                writeError(response, 401, "nonce 已被使用，疑似重放请求");
                return;
            }
        } catch (Exception e) {
            writeError(response, 503, "签名校验服务暂不可用");
            return;
        }

        List<SimpleGrantedAuthority> authorities = new ArrayList<>();
        authorities.add(new SimpleGrantedAuthority("ROLE_OPENAPI"));
        if (StringUtils.hasText(app.getScopes())) {
            for (String scope : app.getScopes().split(",")) {
                if (StringUtils.hasText(scope)) {
                    authorities.add(new SimpleGrantedAuthority("SCOPE_" + scope.trim()));
                }
            }
        }
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(app.getAppKey(), null, authorities));
        TenantContext.setTenantId(app.getTenantId());
        // 透传认证上下文给写接口：appKey 与请求体哈希（幂等指纹）
        request.setAttribute("openapi.appKey", app.getAppKey());
        request.setAttribute("openapi.bodyHash", bodyHash);
        touch(app);
        try {
            filterChain.doFilter(request, response);
        } finally {
            TenantContext.clear();
        }
    }

    private void touch(SysOpenApp app) {
        try {
            SysOpenApp change = new SysOpenApp();
            change.setId(app.getId());
            change.setLastAccessTime(LocalDateTime.now());
            appMapper.updateById(change);
        } catch (Exception ignored) {
            // 访问时间更新失败不影响业务请求
        }
    }

    /** 参数名、参数值分别 URL 编码后按键值排序，再以 & 拼接 */
    private String canonicalQuery(HttpServletRequest request) {
        TreeMap<String, List<String>> params = new TreeMap<>();
        for (Map.Entry<String, String[]> e : request.getParameterMap().entrySet()) {
            List<String> values = new ArrayList<>();
            for (String v : e.getValue()) values.add(v == null ? "" : v);
            values.sort(String::compareTo);
            params.put(e.getKey(), values);
        }
        List<String> pairs = new ArrayList<>();
        for (Map.Entry<String, List<String>> e : params.entrySet()) {
            for (String value : e.getValue()) {
                pairs.add(urlEncode(e.getKey()) + "=" + urlEncode(value));
            }
        }
        return String.join("&", pairs);
    }

    private String urlEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private String sha256Hex(byte[] body) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
    }

    private String hmacHex(String secret, String data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
    }

    private void writeError(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write(objectMapper.writeValueAsString(Result.fail(10002, message)));
    }

    /** 缓存请求体，保证签名计算后下游仍能读取 */
    private static class CachedBodyRequest extends HttpServletRequestWrapper {
        private final byte[] body;

        CachedBodyRequest(HttpServletRequest request) throws IOException {
            super(request);
            try (InputStream in = request.getInputStream();
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                in.transferTo(out);
                this.body = out.toByteArray();
            }
        }

        byte[] getBody() {
            return body;
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream in = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override public int read() { return in.read(); }
                @Override public int read(byte[] b, int off, int len) { return in.read(b, off, len); }
                @Override public boolean isFinished() { return in.available() == 0; }
                @Override public boolean isReady() { return true; }
                @Override public void setReadListener(ReadListener readListener) { }
            };
        }

        @Override
        public java.io.BufferedReader getReader() {
            return new java.io.BufferedReader(new java.io.InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
        }
    }
}
