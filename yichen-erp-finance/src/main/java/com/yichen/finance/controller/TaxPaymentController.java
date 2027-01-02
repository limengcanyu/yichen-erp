package com.yichen.finance.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.finance.dto.SurchargeRateView;
import com.yichen.finance.dto.TaxPaymentPreviewView;
import com.yichen.finance.dto.TaxPaymentView;
import com.yichen.finance.dto.VatTransferView;
import com.yichen.finance.service.SurchargeRateService;
import com.yichen.finance.service.TaxPaymentService;
import com.yichen.finance.service.VatTransferService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 税款缴纳（M149，设计见 {@code docs/tax-payment-design.md}）。
 *
 * <p>三个动作合在一个模块下：<b>增值税月末结转</b>（把 2221-01/02 轧差转入 2221-06）、
 * <b>税款缴纳</b>（借 2221-06 + 2221-03/04/05 / 贷 1001|1002）、<b>附加税费率配置</b>
 * （只影响计提页默认值）。端点前缀 {@code /api/v1/finance/tax-payment}。
 *
 * <p>金额一律由后端从科目余额推，不信任前端传的「可缴上限」；前端传的是「本次缴多少」。
 */
@RestController
@RequestMapping("/api/v1/finance/tax-payment")
@RequiredArgsConstructor
public class TaxPaymentController {

    private final VatTransferService transferService;
    private final TaxPaymentService paymentService;
    private final SurchargeRateService rateService;

    // ---------------------------------------------------------------- 增值税月末结转

    /** 结转预览：底稿三数 + 要记入 2221-06 的额度（只算不写） */
    @GetMapping("/transfer/preview")
    @PreAuthorize("hasAuthority('fin:tax-payment')")
    public Result<VatTransferView> transferPreview(@RequestParam(required = false) String period) {
        return Result.ok(transferService.preview(period));
    }

    /** 结转（同期间已有有效结转单 → 30002；已关账 → 30004；销项进项都为 0 → skipped） */
    @PostMapping("/transfer")
    @PreAuthorize("hasAuthority('fin:tax-payment:post')")
    public Result<VatTransferView> transfer(@RequestParam(required = false) String period,
                                            @RequestParam(required = false) String remark) {
        return Result.ok(transferService.transfer(period, remark));
    }

    /** 反结转：2221-06 已被缴纳时拒绝（30002），要求先作废缴纳单 */
    @PostMapping("/transfer/{id}/reverse")
    @PreAuthorize("hasAuthority('fin:tax-payment:post')")
    public Result<VatTransferView> reverseTransfer(@PathVariable Long id,
                                                   @RequestParam(required = false) String reason) {
        return Result.ok(transferService.reverse(id, reason));
    }

    /** 结转台账 */
    @GetMapping("/transfer")
    @PreAuthorize("hasAuthority('fin:tax-payment')")
    public Result<IPage<VatTransferView>> transferList(
            @RequestParam(required = false) String period,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "1") int pageNum,
            @RequestParam(defaultValue = "10") int pageSize) {
        return Result.ok(transferService.list(period, status, pageNum, pageSize));
    }

    /** 结转详情 */
    @GetMapping("/transfer/{id}")
    @PreAuthorize("hasAuthority('fin:tax-payment')")
    public Result<VatTransferView> transferDetail(@PathVariable Long id) {
        return Result.ok(transferService.detail(id));
    }

    // ---------------------------------------------------------------- 税款缴纳

    /** 缴纳预览：四个应交科目余额 + 本期已缴 + 是否已结转 */
    @GetMapping("/preview")
    @PreAuthorize("hasAuthority('fin:tax-payment')")
    public Result<TaxPaymentPreviewView> preview(@RequestParam(required = false) String period) {
        return Result.ok(paymentService.preview(period));
    }

    /** 缴纳：金额按科目余额驱动，超额 30002 / 五项全 0 时 10001 */
    @PostMapping("/pay")
    @PreAuthorize("hasAuthority('fin:tax-payment:post')")
    public Result<TaxPaymentView> pay(@RequestBody PayRequest req) {
        return Result.ok(paymentService.pay(req.period(), req.payDate(), req.payMethod(),
                req.vatAmount(), req.cityTax(), req.eduTax(), req.localEduTax(),
                req.incomeTax(), req.remark()));
    }

    /** 作废：红冲凭证落缴款日所属期间，原期间必须未关账 */
    @PostMapping("/{id}/reverse")
    @PreAuthorize("hasAuthority('fin:tax-payment:post')")
    public Result<TaxPaymentView> reverse(@PathVariable Long id,
                                          @RequestParam(required = false) String reason) {
        return Result.ok(paymentService.reverse(id, reason));
    }

    /** 缴纳台账 */
    @GetMapping
    @PreAuthorize("hasAuthority('fin:tax-payment')")
    public Result<IPage<TaxPaymentView>> list(
            @RequestParam(required = false) String period,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "1") int pageNum,
            @RequestParam(defaultValue = "10") int pageSize) {
        return Result.ok(paymentService.list(period, status, pageNum, pageSize));
    }

    /** 缴纳详情 */
    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('fin:tax-payment')")
    public Result<TaxPaymentView> detail(@PathVariable Long id) {
        return Result.ok(paymentService.detail(id));
    }

    // ---------------------------------------------------------------- 附加税费率配置

    /** 读配置（未配置时返回系统默认 7%/3%/2%） */
    @GetMapping("/rate")
    @PreAuthorize("hasAuthority('fin:tax-payment')")
    public Result<SurchargeRateView> rate() {
        return Result.ok(rateService.view());
    }

    /** 存配置（只影响计提页默认值，不改已落库单据的税率快照） */
    @PutMapping("/rate")
    @PreAuthorize("hasAuthority('fin:tax-payment:post')")
    public Result<SurchargeRateView> saveRate(@RequestBody RateRequest req) {
        return Result.ok(rateService.save(req.cityRate(), req.eduRate(), req.localEduRate()));
    }

    // ---------------------------------------------------------------- 请求体

    /** 缴纳请求；五个金额都可空（视为 0），但五项全 0 会被拒 */
    public record PayRequest(String period, LocalDate payDate, String payMethod,
                             BigDecimal vatAmount, BigDecimal cityTax,
                             BigDecimal eduTax, BigDecimal localEduTax,
                             BigDecimal incomeTax, String remark) {
    }

    /** 税率配置请求；都为空时取系统默认 */
    public record RateRequest(BigDecimal cityRate, BigDecimal eduRate, BigDecimal localEduRate) {
    }
}
