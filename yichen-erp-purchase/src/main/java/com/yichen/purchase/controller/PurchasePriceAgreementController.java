package com.yichen.purchase.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.purchase.dto.PurchasePriceAgreementRequest;
import com.yichen.purchase.dto.PurchasePriceQuoteView;
import com.yichen.purchase.entity.PurchasePriceAgreement;
import com.yichen.purchase.service.PurchasePriceAgreementService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;

/**
 * 供应商价格协议（M136）。
 *
 * <p>权限分两档（设计 D10）：管理接口用 {@code purchase:price}；取价接口用采购组公共码 {@code biz:purchase}
 * ——开单、页面选物料都要调它，只给 {@code purchase:price} 会让没配协议维护权限的采购员调不到价。</p>
 */
@RestController
@RequestMapping("/api/v1/purchase/price-agreements")
@RequiredArgsConstructor
public class PurchasePriceAgreementController {

    private final PurchasePriceAgreementService agreementService;

    @GetMapping
    @PreAuthorize("hasAuthority('purchase:price')")
    public Result<IPage<PurchasePriceAgreement>> list(@RequestParam(defaultValue = "1") long pageNum,
                                                      @RequestParam(defaultValue = "20") long pageSize,
                                                      @RequestParam(required = false) String keyword,
                                                      @RequestParam(required = false) Long supplierId,
                                                      @RequestParam(required = false) Long materialId,
                                                      @RequestParam(required = false) String status) {
        return Result.ok(agreementService.page(pageNum, pageSize, keyword, supplierId, materialId, status));
    }

    /**
     * 取价：协议 > 物料参考进价 > 无（设计 D3），并附最近成交提示（设计 D7，不参与取价）。
     *
     * @param date 取价基准日，可空（按今天）；订单传单据日期，避免「补录上月单取到本月价」
     */
    @GetMapping("/quote")
    @PreAuthorize("hasAuthority('biz:purchase')")
    public Result<PurchasePriceQuoteView> quote(@RequestParam(required = false) Long supplierId,
                                                @RequestParam(required = false) Long materialId,
                                                @RequestParam(required = false)
                                                @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return Result.ok(agreementService.quote(supplierId, materialId, date));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('purchase:price')")
    public Result<PurchasePriceAgreement> detail(@PathVariable Long id) {
        return Result.ok(agreementService.detail(id));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('purchase:price')")
    public Result<PurchasePriceAgreement> create(@RequestBody PurchasePriceAgreementRequest req) {
        return Result.ok(agreementService.create(req));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('purchase:price')")
    public Result<PurchasePriceAgreement> update(@PathVariable Long id,
                                                 @RequestBody PurchasePriceAgreementRequest req) {
        return Result.ok(agreementService.update(id, req));
    }

    @PostMapping("/{id}/status")
    @PreAuthorize("hasAuthority('purchase:price')")
    public Result<PurchasePriceAgreement> setStatus(@PathVariable Long id, @RequestParam String status) {
        return Result.ok(agreementService.setStatus(id, status));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('purchase:price')")
    public Result<Void> delete(@PathVariable Long id) {
        agreementService.delete(id);
        return Result.ok();
    }
}
