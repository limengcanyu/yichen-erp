package com.yichen.system.controller;

import com.yichen.common.Result;
import com.yichen.system.dto.OrgNode;
import com.yichen.system.entity.SysOrg;
import com.yichen.system.service.SysOrgService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 组织架构：树查询、扁平列表、增删改。
 * 读写要求 sys:org；/all 额外放行 sys:user（用户弹窗选组织用）。
 */
@RestController
@RequestMapping("/api/v1/system/orgs")
@RequiredArgsConstructor
public class SysOrgController {

    private final SysOrgService orgService;

    @GetMapping("/tree")
    @PreAuthorize("hasAnyAuthority('sys:org', 'sys:user')")
    public Result<List<OrgNode>> tree() {
        return Result.ok(orgService.tree());
    }

    @GetMapping("/all")
    @PreAuthorize("hasAnyAuthority('sys:org', 'sys:user')")
    public Result<List<SysOrg>> all() {
        return Result.ok(orgService.lambdaQuery()
                .orderByAsc(SysOrg::getSortNo)
                .orderByAsc(SysOrg::getId)
                .list());
    }

    @PostMapping
    @PreAuthorize("hasAuthority('sys:org')")
    public Result<SysOrg> create(@RequestBody SysOrg org) {
        org.setId(null);
        return Result.ok(orgService.createOrg(org));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('sys:org')")
    public Result<SysOrg> update(@PathVariable Long id, @RequestBody SysOrg org) {
        return Result.ok(orgService.updateOrg(id, org));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('sys:org')")
    public Result<Void> delete(@PathVariable Long id) {
        orgService.deleteOrg(id);
        return Result.ok();
    }
}
