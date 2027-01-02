package com.yichen.finance.controller;

import com.yichen.common.Result;
import com.yichen.finance.dto.VatFilingView;
import com.yichen.finance.service.VatFilingService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 增值税申报底稿（M147，设计见 {@code docs/vat-filing-design.md}）。
 *
 * <p>只读报表：一个端点，按期间出主表（销项 / 进项 / 留抵 / 应纳）+ 分税率附表 + 未拆税历史行。
 * 权限复用 {@code fin:report}（D8：口径类报表不新增权限码，省掉迁移与角色授权两处改动）。
 */
@RestController
@RequestMapping("/api/v1/finance/vat-filing")
@RequiredArgsConstructor
public class VatFilingController {

    private final VatFilingService service;

    /** @param period yyyy-MM，留空取当月 */
    @GetMapping
    @PreAuthorize("hasAuthority('fin:report')")
    public Result<VatFilingView> view(@RequestParam(required = false) String period) {
        return Result.ok(service.view(period));
    }
}
