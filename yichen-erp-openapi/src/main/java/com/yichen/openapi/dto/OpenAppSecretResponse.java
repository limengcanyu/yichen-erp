package com.yichen.openapi.dto;

import com.yichen.openapi.entity.SysOpenApp;
import lombok.Data;

import java.util.Arrays;
import java.util.List;

/** 应用信息 + 一次性明文密钥（仅创建/重置返回） */
@Data
public class OpenAppSecretResponse {
    private Long id;
    private String name;
    private String appKey;
    private String appSecret;
    private List<String> scopes;
    private String status;

    public static OpenAppSecretResponse of(SysOpenApp app, String plainSecret) {
        OpenAppSecretResponse r = new OpenAppSecretResponse();
        r.setId(app.getId());
        r.setName(app.getName());
        r.setAppKey(app.getAppKey());
        r.setAppSecret(plainSecret);
        r.setStatus(app.getStatus());
        r.setScopes(app.getScopes() == null || app.getScopes().isBlank()
                ? List.of() : Arrays.asList(app.getScopes().split(",")));
        return r;
    }
}
