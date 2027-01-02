package com.yichen.finance.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.finance.dto.SurchargeDocView;
import com.yichen.finance.dto.SurchargePreviewView;
import com.yichen.finance.entity.FinSurchargeProvision;
import com.yichen.finance.service.SurchargeProvisionService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;

/**
 * 附加税费计提（M148，设计见 {@code docs/surcharge-provision-design.md}）。
 *
 * <p>四个端点：预览（基数读 M147 应纳额，只算不写）/ 计提（单据 + 凭证）/ 作废（红冲）/ 台账与详情。
 * 城建税率由前端传（不传取上一张单快照，再没有就 7%），随单据快照落库。
 */
@RestController
@RequestMapping("/api/v1/finance/surcharge-provision")
@RequiredArgsConstructor
public class SurchargeProvisionController {

    private final SurchargeProvisionService service;

    /** 预览：同时给出 M147 的销项 / 进项 / 留抵，供页面自己勾稽基数是怎么来的 */
    @GetMapping("/preview")
    @PreAuthorize("hasAuthority('fin:surcharge')")
    public Result<SurchargePreviewView> preview(@RequestParam(required = false) String period,
                                                @RequestParam(required = false) BigDecimal cityRate) {
        return Result.ok(service.preview(period, cityRate));
    }

    /** 计提（同期间已有有效单 → 30002；期间已关账 → 30004；留抵月份返回 skipped 而非报错） */
    @PostMapping
    @PreAuthorize("hasAuthority('fin:surcharge:post')")
    public Result<SurchargeDocView> generate(@RequestParam(required = false) String period,
                                             @RequestParam(required = false) BigDecimal cityRate,
                                             @RequestParam(required = false) String remark) {
        return Result.ok(service.generate(period, cityRate, remark));
    }

    /** 作废：红冲凭证落原期间，原期间必须未关账 */
    @PostMapping("/{id}/reverse")
    @PreAuthorize("hasAuthority('fin:surcharge:post')")
    public Result<SurchargeDocView> reverse(@PathVariable Long id,
                                            @RequestParam(required = false) String reason) {
        return Result.ok(service.reverse(id, reason));
    }

    /** 台账 */
    @GetMapping
    @PreAuthorize("hasAuthority('fin:surcharge')")
    public Result<IPage<FinSurchargeProvision>> list(
            @RequestParam(required = false) String period,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "1") int pageNum,
            @RequestParam(defaultValue = "10") int pageSize) {
        return Result.ok(service.list(period, status, pageNum, pageSize));
    }

    /** 详情：三项税率与税额快照 + 凭证号 */
    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('fin:surcharge')")
    public Result<SurchargeDocView> detail(@PathVariable Long id) {
        return Result.ok(service.detail(id));
    }
}
