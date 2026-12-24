package com.yichen.finance.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.finance.dto.ImpairmentDocView;
import com.yichen.finance.dto.ImpairmentItemUpdateRequest;
import com.yichen.finance.dto.ImpairmentOverviewView;
import com.yichen.finance.entity.FinInventoryImpairment;
import com.yichen.finance.service.InventoryImpairmentService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

/**
 * 存货跌价准备与可变现净值（M73）。
 * <p>路由说明：{@code /overview}、{@code /generate} 是字面量段，Spring MVC 的模式比较优先匹配字面量，
 * 不会把 "overview" 当成 {@code /{id}} 的 id。
 */
@RestController
@RequestMapping("/api/v1/finance/impairment")
@RequiredArgsConstructor
public class InventoryImpairmentController {

    private final InventoryImpairmentService impairmentService;

    /** 期间总览；该期间还没有单据时返回一份「预演」数字（status/docId 为空） */
    @GetMapping("/overview")
    @PreAuthorize("hasAuthority('fin:impairment')")
    public Result<ImpairmentOverviewView> overview(@RequestParam String period) {
        return Result.ok(impairmentService.overview(period));
    }

    /** 生成（或重算草稿）某期间的计提单 */
    @PostMapping("/generate")
    @PreAuthorize("hasAuthority('fin:impairment')")
    public Result<ImpairmentDocView> generate(@RequestParam String period) {
        return Result.ok(impairmentService.generate(period));
    }

    @GetMapping
    @PreAuthorize("hasAuthority('fin:impairment')")
    public Result<IPage<FinInventoryImpairment>> page(@RequestParam(defaultValue = "1") long pageNum,
                                                      @RequestParam(defaultValue = "20") long pageSize,
                                                      @RequestParam(required = false) String period,
                                                      @RequestParam(required = false) String status) {
        return Result.ok(impairmentService.list(period, status, (int) pageNum, (int) pageSize));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('fin:impairment')")
    public Result<ImpairmentDocView> detail(@PathVariable Long id) {
        return Result.ok(impairmentService.detail(id));
    }

    /** 改一行可变现净值参数（仅草稿）：改完立即重算该行与单据汇总 */
    @PutMapping("/{id}/item/{itemId}")
    @PreAuthorize("hasAuthority('fin:impairment')")
    public Result<ImpairmentDocView> updateItem(@PathVariable Long id,
                                                @PathVariable Long itemId,
                                                @RequestBody ImpairmentItemUpdateRequest req) {
        return Result.ok(impairmentService.updateItem(id, itemId, req));
    }

    /** 记账：按差额出「一张」凭证（借 6702 / 贷 1471，或反向转回），差额为 0 不出凭证 */
    @PostMapping("/{id}/post")
    @PreAuthorize("hasAuthority('fin:impairment:post')")
    public Result<ImpairmentDocView> post(@PathVariable Long id) {
        return Result.ok(impairmentService.post(id));
    }

    /** 作废（仅草稿） */
    @PostMapping("/{id}/close")
    @PreAuthorize("hasAuthority('fin:impairment')")
    public Result<ImpairmentDocView> close(@PathVariable Long id,
                                           @RequestParam(required = false) String reason) {
        return Result.ok(impairmentService.close(id, reason));
    }
}
