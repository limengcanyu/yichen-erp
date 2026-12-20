package com.yichen.openapi.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.framework.config.TenantContext;
import com.yichen.openapi.dto.OpenAppCreateRequest;
import com.yichen.openapi.dto.OpenAppSecretResponse;
import com.yichen.openapi.dto.OpenAppView;
import com.yichen.openapi.entity.SysOpenApp;
import com.yichen.openapi.mapper.SysOpenAppMapper;
import com.yichen.openapi.security.OpenApiSecretCipher;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/**
 * 开放平台应用管理。sys_open_app 为全局表，所有操作必须显式校验归属租户。
 */
@Service
@RequiredArgsConstructor
public class OpenAppService {

    public static final Set<String> ALLOWED_SCOPES = Set.of(
            "base:read", "inventory:read", "purchase:read", "sales:read",
            "inventory:write", "purchase:write", "sales:write");

    private final SysOpenAppMapper appMapper;
    private final OpenApiSecretCipher secretCipher;
    private final SecureRandom random = new SecureRandom();

    @Transactional
    public OpenAppSecretResponse create(OpenAppCreateRequest req) {
        Long tenantId = requireTenant();
        if (!StringUtils.hasText(req.getName())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "应用名称不能为空");
        }
        if (req.getScopes() == null || req.getScopes().isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "至少选择一个访问范围");
        }
        List<String> scopes = req.getScopes().stream().map(String::trim).distinct().toList();
        for (String scope : scopes) {
            if (!ALLOWED_SCOPES.contains(scope)) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "不支持的访问范围：" + scope);
            }
        }

        String appKey = generateAppKey();
        String plainSecret = generateSecret();
        SysOpenApp app = new SysOpenApp();
        app.setTenantId(tenantId);
        app.setName(req.getName().trim());
        app.setAppKey(appKey);
        app.setAppSecretCipher(secretCipher.encrypt(plainSecret));
        app.setScopes(String.join(",", scopes));
        app.setStatus("ENABLED");
        app.setRemark(req.getRemark());
        appMapper.insert(app);
        return OpenAppSecretResponse.of(app, plainSecret);
    }

    public List<OpenAppView> list() {
        Long tenantId = requireTenant();
        return appMapper.selectList(new LambdaQueryWrapper<SysOpenApp>()
                        .eq(SysOpenApp::getTenantId, tenantId)
                        .orderByDesc(SysOpenApp::getCreatedTime))
                .stream().map(OpenAppView::of).toList();
    }

    @Transactional
    public OpenAppSecretResponse resetSecret(Long id) {
        SysOpenApp app = requireOwned(id);
        String plainSecret = generateSecret();
        app.setAppSecretCipher(secretCipher.encrypt(plainSecret));
        appMapper.updateById(app);
        return OpenAppSecretResponse.of(app, plainSecret);
    }

    @Transactional
    public void changeStatus(Long id, boolean enabled) {
        SysOpenApp app = requireOwned(id);
        app.setStatus(enabled ? "ENABLED" : "DISABLED");
        appMapper.updateById(app);
    }

    private SysOpenApp requireOwned(Long id) {
        Long tenantId = requireTenant();
        SysOpenApp app = appMapper.selectById(id);
        if (app == null || !tenantId.equals(app.getTenantId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "应用不存在");
        }
        return app;
    }

    private Long requireTenant() {
        Long tenantId = TenantContext.getTenantId();
        if (tenantId == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "缺少租户上下文");
        }
        return tenantId;
    }

    private String generateAppKey() {
        for (int i = 0; i < 3; i++) {
            byte[] bytes = new byte[12];
            random.nextBytes(bytes);
            String key = "ak_" + HexFormat.of().formatHex(bytes);
            Long count = appMapper.selectCount(new LambdaQueryWrapper<SysOpenApp>()
                    .eq(SysOpenApp::getAppKey, key));
            if (count == 0) return key;
        }
        throw new BusinessException(ErrorCode.SYSTEM_ERROR, "生成应用标识失败，请重试");
    }

    private String generateSecret() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return "sk_" + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
