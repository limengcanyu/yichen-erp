package com.yichen.openapi.dto;

import com.yichen.openapi.entity.SysOpenApp;
import lombok.Data;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;

/** 应用列表视图：绝不含密钥或密文 */
@Data
public class OpenAppView {
    private Long id;
    private String name;
    private String appKey;
    private List<String> scopes;
    private String status;
    private LocalDateTime lastAccessTime;
    private LocalDateTime createdTime;
    private String remark;

    public static OpenAppView of(SysOpenApp app) {
        OpenAppView v = new OpenAppView();
        v.setId(app.getId());
        v.setName(app.getName());
        v.setAppKey(app.getAppKey());
        v.setScopes(app.getScopes() == null || app.getScopes().isBlank()
                ? List.of() : Arrays.asList(app.getScopes().split(",")));
        v.setStatus(app.getStatus());
        v.setLastAccessTime(app.getLastAccessTime());
        v.setCreatedTime(app.getCreatedTime());
        v.setRemark(app.getRemark());
        return v;
    }
}
