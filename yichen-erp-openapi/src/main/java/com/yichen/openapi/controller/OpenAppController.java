package com.yichen.openapi.controller;

import com.yichen.common.Result;
import com.yichen.openapi.dto.OpenAppCreateRequest;
import com.yichen.openapi.dto.OpenAppSecretResponse;
import com.yichen.openapi.dto.OpenAppView;
import com.yichen.openapi.service.OpenAppService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/** 开放平台应用管理（管理端 JWT 鉴权） */
@RestController
@RequestMapping("/api/v1/openapi/apps")
@RequiredArgsConstructor
public class OpenAppController {

    private final OpenAppService appService;

    @GetMapping
    @PreAuthorize("hasAnyAuthority('openapi:app', 'openapi:app:manage')")
    public Result<List<OpenAppView>> list() {
        return Result.ok(appService.list());
    }

    @PostMapping
    @PreAuthorize("hasAuthority('openapi:app:manage')")
    public Result<OpenAppSecretResponse> create(@RequestBody OpenAppCreateRequest req) {
        return Result.ok(appService.create(req));
    }

    @PostMapping("/{id}/reset-secret")
    @PreAuthorize("hasAuthority('openapi:app:reset')")
    public Result<OpenAppSecretResponse> resetSecret(@PathVariable Long id) {
        return Result.ok(appService.resetSecret(id));
    }

    @PostMapping("/{id}/enable")
    @PreAuthorize("hasAuthority('openapi:app:manage')")
    public Result<Void> enable(@PathVariable Long id) {
        appService.changeStatus(id, true);
        return Result.ok();
    }

    @PostMapping("/{id}/disable")
    @PreAuthorize("hasAuthority('openapi:app:manage')")
    public Result<Void> disable(@PathVariable Long id) {
        appService.changeStatus(id, false);
        return Result.ok();
    }
}
