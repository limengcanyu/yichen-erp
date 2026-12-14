package com.yichen.openapi.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.common.Result;
import com.yichen.openapi.security.OpenApiSignatureFilter;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

import java.nio.charset.StandardCharsets;

/** 开放平台独立安全链：只匹配 /api/v1/open/**，使用 HMAC 签名而非 JWT */
@Configuration
@EnableWebSecurity
@RequiredArgsConstructor
public class OpenApiSecurityConfig {

    private final OpenApiSignatureFilter signatureFilter;
    private final ObjectMapper objectMapper;

    @Bean
    @Order(1)
    public SecurityFilterChain openApiSecurityFilterChain(HttpSecurity http) throws Exception {
        http
                .securityMatcher("/api/v1/open/**")
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth.anyRequest().authenticated())
                .exceptionHandling(ex -> ex.authenticationEntryPoint((request, response, e) -> {
                    response.setStatus(401);
                    response.setCharacterEncoding(StandardCharsets.UTF_8.name());
                    response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                    response.getWriter().write(objectMapper.writeValueAsString(
                            Result.fail(10002, "开放平台签名认证失败")));
                }))
                .addFilterBefore(signatureFilter, UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }
}
