package com.yichen.finance.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.finance.dto.BadDebtDocView;
import com.yichen.finance.dto.BadDebtPreviewView;
import com.yichen.finance.entity.FinBadDebtProvision;
import com.yichen.finance.service.BadDebtProvisionService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 应收坏账准备计提（M142，设计见 {@code docs/bad-debt-provision-design.md}）。
 *
 * <p>四个端点：预览（只算不写）/ 生成（单据 + 凭证）/ 作废（红冲）/ 台账与详情。
 * 比例由前端传（不传走默认 1%/5%/20%/50%），随单据快照落库。
 */
@RestController
@RequestMapping("/api/v1/finance/bad-debts")
@RequiredArgsConstructor
public class BadDebtProvisionController {

    private final BadDebtProvisionService service;

    /** 预览：四档金额来自账龄服务，比例可调；同时给出能否直接生成与阻塞原因 */
    @GetMapping("/preview")
    @PreAuthorize("hasAuthority('fin:baddebts')")
    public Result<BadDebtPreviewView> preview(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf,
            @RequestParam(required = false) BigDecimal rate0To30,
            @RequestParam(required = false) BigDecimal rate31To60,
            @RequestParam(required = false) BigDecimal rate61To90,
            @RequestParam(required = false) BigDecimal rateOver90) {
        return Result.ok(service.preview(asOf, rate0To30, rate31To60, rate61To90, rateOver90));
    }

    /** 生成计提单（同期间已有有效单 → 30002；期间已关账 → 30004） */
    @PostMapping
    @PreAuthorize("hasAuthority('fin:baddebts:post')")
    public Result<BadDebtDocView> generate(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf,
            @RequestParam(required = false) BigDecimal rate0To30,
            @RequestParam(required = false) BigDecimal rate31To60,
            @RequestParam(required = false) BigDecimal rate61To90,
            @RequestParam(required = false) BigDecimal rateOver90,
            @RequestParam(required = false) String remark) {
        return Result.ok(service.generate(asOf, rate0To30, rate31To60, rate61To90, rateOver90, remark));
    }

    /** 作废：红冲凭证落原期间期末，原期间必须未关账 */
    @PostMapping("/{id}/reverse")
    @PreAuthorize("hasAuthority('fin:baddebts:post')")
    public Result<BadDebtDocView> reverse(@PathVariable Long id,
                                          @RequestParam(required = false) String reason) {
        return Result.ok(service.reverse(id, reason));
    }

    /** 台账 */
    @GetMapping
    @PreAuthorize("hasAuthority('fin:baddebts')")
    public Result<IPage<FinBadDebtProvision>> list(
            @RequestParam(required = false) String period,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "1") int pageNum,
            @RequestParam(defaultValue = "10") int pageSize) {
        return Result.ok(service.list(period, status, pageNum, pageSize));
    }

    /** 详情：四档快照 + 凭证号 */
    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('fin:baddebts')")
    public Result<BadDebtDocView> detail(@PathVariable Long id) {
        return Result.ok(service.detail(id));
    }
}
