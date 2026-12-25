package com.yichen.finance.controller;

import com.yichen.common.Result;
import com.yichen.common.spi.PartnerRef;
import com.yichen.finance.dto.ArapStatementView;
import com.yichen.finance.service.ArapStatementService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;

/**
 * 往来对账单（M83）：<b>两个接口全部只读</b>。
 *
 * <p>权限只有一个只读码 {@code fin:arap-statement}：对账单是「陈述」不是「记账」，
 * 不该顺带授予 {@code fin:receivable} / {@code fin:settle} 的核销能力（设计 D10/D13）。</p>
 *
 * <p>也不复用 {@code report:analysis}：那会让「谁能看经营分析」与「谁能给客户发账单」绑在一起。</p>
 */
@RestController
@RequestMapping("/api/v1/finance/arap-statement")
@RequiredArgsConstructor
public class ArapStatementController {

    private final ArapStatementService service;

    /**
     * 一份对账单：期初 → 本期四类事件明细 → 期末，附期末未结清单。
     *
     * @param type      RECEIVABLE（应收，默认）/ PAYABLE（应付）
     * @param partnerId 往来单位 id（必填）
     * @param from      起始日期（必填，含当天）
     * @param to        截止日期（必填，含当天，不得晚于今天，跨度 ≤ 1 年）
     */
    @GetMapping
    @PreAuthorize("hasAuthority('fin:arap-statement')")
    public Result<ArapStatementView> statement(
            @RequestParam(required = false) String type,
            @RequestParam(required = false) Long partnerId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return Result.ok(service.statement(type, partnerId, from, to));
    }

    /**
     * 往来单位远程搜索（编码或名称模糊，≤50 条）。
     * <p>关键字为空返回空列表：几万客户全量拉进下拉没有意义，前端必须是远程搜索模式。
     */
    @GetMapping("/partners")
    @PreAuthorize("hasAuthority('fin:arap-statement')")
    public Result<List<PartnerRef>> partners(@RequestParam(required = false) String type,
                                             @RequestParam(required = false) String keyword) {
        return Result.ok(service.partners(type, keyword));
    }
}
