package com.yichen.report.controller;

import com.yichen.common.Result;
import com.yichen.report.dto.SerialSearchRow;
import com.yichen.report.dto.SerialTraceView;
import com.yichen.report.service.SerialTraceService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 序列号追溯（M65）：正查（序列号 → 客户）+ 反查（客户 → 序列号）。全部只读。
 *
 * <p>权限复用 {@code report:analysis}——**零新权限码**（M61 委外台账同一做法，坑 62 的教训：
 * 报表类能复用既有权限就不新开，省掉改角色授权那一处）。</p>
 */
@RestController
@RequestMapping("/api/v1/reports/serial")
@RequiredArgsConstructor
public class SerialTraceController {

    private final SerialTraceService serialTraceService;

    /** 正查：一个序列号的完整履历（来源、时间线、当前在库、关联工单用料） */
    @GetMapping("/trace")
    @PreAuthorize("hasAuthority('report:analysis')")
    public Result<SerialTraceView> trace(@RequestParam String serialNo) {
        return Result.ok(serialTraceService.trace(serialNo));
    }

    /** 反查：某客户买到过哪些序列号（默认最多 100 行，上限 500） */
    @GetMapping("/by-customer")
    @PreAuthorize("hasAuthority('report:analysis')")
    public Result<List<SerialSearchRow>> byCustomer(
            @RequestParam Long customerId,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) Integer limit) {
        return Result.ok(serialTraceService.searchByCustomer(customerId, keyword, limit));
    }
}
