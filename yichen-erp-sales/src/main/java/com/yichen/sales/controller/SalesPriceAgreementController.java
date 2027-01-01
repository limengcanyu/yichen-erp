package com.yichen.sales.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.sales.dto.PriceQuoteView;
import com.yichen.sales.dto.SalesPriceAgreementRequest;
import com.yichen.sales.entity.SalesPriceAgreement;
import com.yichen.sales.service.SalesPriceAgreementService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 客户价格协议（M135）。
 *
 * <p>权限分两档（设计 D10）：管理接口用 {@code sales:price}；取价接口用销售组公共码 {@code biz:sales}
 * ——开单、报价、页面选物料都要调它，只给 {@code sales:price} 会让没配协议维护权限的销售调不到价。</p>
 */
@RestController
@RequestMapping("/api/v1/sales/price-agreements")
@RequiredArgsConstructor
public class SalesPriceAgreementController {

    private final SalesPriceAgreementService agreementService;

    @GetMapping
    @PreAuthorize("hasAuthority('sales:price')")
    public Result<IPage<SalesPriceAgreement>> list(@RequestParam(defaultValue = "1") long pageNum,
                                                   @RequestParam(defaultValue = "20") long pageSize,
                                                   @RequestParam(required = false) String keyword,
                                                   @RequestParam(required = false) Long customerId,
                                                   @RequestParam(required = false) Long materialId,
                                                   @RequestParam(required = false) String status) {
        return Result.ok(agreementService.page(pageNum, pageSize, keyword, customerId, materialId, status));
    }

    /**
     * 取价：协议 > 物料参考价 > 无（设计 D3）。开单与报价共用同一条口径。
     *
     * @param quantity 数量，可空（按 1 件）
     * @param date     取价基准日，可空（按今天）；订单/报价传单据日期，避免「补录上月单取到本月价」
     */
    @GetMapping("/quote")
    @PreAuthorize("hasAuthority('biz:sales')")
    public Result<PriceQuoteView> quote(@RequestParam(required = false) Long customerId,
                                        @RequestParam(required = false) Long materialId,
                                        @RequestParam(required = false) BigDecimal quantity,
                                        @RequestParam(required = false)
                                        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return Result.ok(agreementService.quote(customerId, materialId, quantity, date));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('sales:price')")
    public Result<SalesPriceAgreement> detail(@PathVariable Long id) {
        return Result.ok(agreementService.detail(id));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('sales:price')")
    public Result<SalesPriceAgreement> create(@RequestBody SalesPriceAgreementRequest req) {
        return Result.ok(agreementService.create(req));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('sales:price')")
    public Result<SalesPriceAgreement> update(@PathVariable Long id, @RequestBody SalesPriceAgreementRequest req) {
        return Result.ok(agreementService.update(id, req));
    }

    @PostMapping("/{id}/status")
    @PreAuthorize("hasAuthority('sales:price')")
    public Result<SalesPriceAgreement> setStatus(@PathVariable Long id, @RequestParam String status) {
        return Result.ok(agreementService.setStatus(id, status));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('sales:price')")
    public Result<Void> delete(@PathVariable Long id) {
        agreementService.delete(id);
        return Result.ok();
    }
}
