package com.yichen.framework.config;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.util.Date;

/**
 * JWT 工具类
 */
@Component
public class JwtUtil {

    @Value("${yichen.jwt.secret:yichen-erp-secret-key-must-be-at-least-32-characters-long}")
    private String secret;

    @Value("${yichen.jwt.expiration:86400000}")
    private long expiration;

    private SecretKey getKey() {
        return Keys.hmacShaKeyFor(Decoders.BASE64.decode(
                java.util.Base64.getEncoder().encodeToString(secret.getBytes())));
    }

    public String generateToken(Long userId, String username, Long tenantId, java.util.List<String> permissions) {
        Date now = new Date();
        return Jwts.builder()
                .subject(String.valueOf(userId))
                .claim("username", username)
                .claim("tenantId", tenantId)
                .claim("perms", permissions == null ? java.util.List.of() : permissions)
                .issuedAt(now)
                .expiration(new Date(now.getTime() + expiration))
                .signWith(getKey())
                .compact();
    }

    public Claims parseToken(String token) {
        return Jwts.parser().verifyWith(getKey()).build().parseSignedClaims(token).getPayload();
    }

    public Long getUserId(String token) {
        return Long.valueOf(parseToken(token).getSubject());
    }

    public Long getTenantId(String token) {
        Number tenantId = parseToken(token).get("tenantId", Number.class);
        return tenantId == null ? null : tenantId.longValue();
    }

    @SuppressWarnings("unchecked")
    public String getUsername(String token) {
        Object username = parseToken(token).get("username");
        return username == null ? null : username.toString();
    }

    @SuppressWarnings("unchecked")
    public java.util.List<String> getPermissions(String token) {
        Object perms = parseToken(token).get("perms");
        return perms instanceof java.util.List<?> list ? (java.util.List<String>) list : java.util.List.of();
    }
}
