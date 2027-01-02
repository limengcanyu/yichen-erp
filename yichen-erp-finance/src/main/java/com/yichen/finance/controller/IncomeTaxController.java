package com.yichen.finance.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.finance.dto.IncomeTaxPreviewView;
import com.yichen.finance.dto.IncomeTaxView;
import com.yichen.finance.service.IncomeTaxService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;

/**
 * 企业所得税季度预缴（M150，设计见 {@code docs/income-tax-design.md}）。
 *
 * <p>与 M149 {@code /finance/tax-payment} 的分工：本模块<b>只做计提</b>（借 6801 / 贷 2221-07），
 * 缴纳走 M149 的缴纳单第五项（{@code incomeTaxAmount}）——两个缴纳入口会让「本期已缴多少」
 * 出现两个数（坑 62）。
 *
 * <p>金额一律由后端从利润表推，前端只传「期间」和「税率」；税率随单快照，不建配置表（D5）。
 */
@RestController
@RequestMapping("/api/v1/finance/income-tax")
@RequiredArgsConstructor
public class IncomeTaxController {

    private final IncomeTaxService incomeTaxService;

    /** 预缴预览：本年累计利润 → 应纳税额 → 减已预缴 = 本次（只算不写） */
    @GetMapping("/preview")
    @PreAuthorize("hasAuthority('fin:income-tax')")
    public Result<IncomeTaxPreviewView> preview(@RequestParam(required = false) String period,
                                                @RequestParam(required = false) BigDecimal taxRate) {
        return Result.ok(incomeTaxService.preview(period, taxRate));
    }

    /** 计提：同季度已有有效单 → 30002；已关账 → 30004；亏损 / 已缴足 → skipped 不落库 */
    @PostMapping
    @PreAuthorize("hasAuthority('fin:income-tax:post')")
    public Result<IncomeTaxView> generate(@RequestBody GenerateRequest req) {
        return Result.ok(incomeTaxService.generate(req.period(), req.taxRate(), req.remark()));
    }

    /** 作废：红冲凭证落原期间，原期间必须未关账 */
    @PostMapping("/{id}/reverse")
    @PreAuthorize("hasAuthority('fin:income-tax:post')")
    public Result<IncomeTaxView> reverse(@PathVariable Long id,
                                         @RequestParam(required = false) String reason) {
        return Result.ok(incomeTaxService.reverse(id, reason));
    }

    /** 预缴台账 */
    @GetMapping
    @PreAuthorize("hasAuthority('fin:income-tax')")
    public Result<IPage<IncomeTaxView>> list(
            @RequestParam(required = false) String period,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "1") int pageNum,
            @RequestParam(defaultValue = "10") int pageSize) {
        return Result.ok(incomeTaxService.list(period, status, pageNum, pageSize));
    }

    /** 预缴详情 */
    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('fin:income-tax')")
    public Result<IncomeTaxView> detail(@PathVariable Long id) {
        return Result.ok(incomeTaxService.detail(id));
    }

    /** 计提请求；税率可空（退回上一张单快照 → 25%） */
    public record GenerateRequest(String period, BigDecimal taxRate, String remark) {
    }
}
