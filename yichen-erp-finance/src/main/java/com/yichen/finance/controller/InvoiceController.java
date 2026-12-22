package com.yichen.finance.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.finance.dto.InvoiceCreateRequest;
import com.yichen.finance.dto.InvoiceIssueRequest;
import com.yichen.finance.dto.RedInvoiceCreateRequest;
import com.yichen.finance.entity.FinInvoice;
import com.yichen.finance.service.InvoiceService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

/** 发票管理：销项开票 / 进项票登记 */
@RestController
@RequestMapping("/api/v1/finance/invoices")
@RequiredArgsConstructor
public class InvoiceController {

    private final InvoiceService invoiceService;

    @GetMapping
    @PreAuthorize("hasAuthority('fin:invoice')")
    public Result<IPage<FinInvoice>> page(@RequestParam(defaultValue = "1") long pageNum,
                                          @RequestParam(defaultValue = "20") long pageSize,
                                          @RequestParam(required = false) String invoiceType,
                                          @RequestParam(required = false) String status,
                                          @RequestParam(required = false) String keyword,
                                          @RequestParam(required = false) Long targetId,
                                          @RequestParam(required = false) String purchaseOrderNo,
                                          @RequestParam(required = false) String direction) {
        return Result.ok(invoiceService.page(pageNum, pageSize, invoiceType, status, keyword,
                targetId, purchaseOrderNo, direction));
    }

    /** 按入库行开票的候选行（M12-K-B）：返回该应付单对应入库单中仍有未开票数量的行 */
    @GetMapping("/receive-lines")
    @PreAuthorize("hasAuthority('fin:invoice')")
    public Result<java.util.List<com.yichen.common.spi.ReceiveLine>> receiveLines(@RequestParam Long payableId) {
        return Result.ok(invoiceService.openReceiveLines(payableId));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('fin:invoice')")
    public Result<FinInvoice> detail(@PathVariable Long id) {
        return Result.ok(invoiceService.detail(id));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('fin:invoice:issue')")
    public Result<FinInvoice> create(@RequestBody InvoiceCreateRequest req) {
        return Result.ok(invoiceService.create(req));
    }

    @PostMapping("/{id}/issue")
    @PreAuthorize("hasAuthority('fin:invoice:issue')")
    public Result<FinInvoice> issue(@PathVariable Long id, @RequestBody InvoiceIssueRequest req) {
        return Result.ok(invoiceService.issue(id, req));
    }

    /** 建红字发票（M46）：引用原发票，只冲金额，不改原票状态、不生成凭证 */
    @PostMapping("/red")
    @PreAuthorize("hasAuthority('fin:invoice:red')")
    public Result<FinInvoice> createRed(@RequestBody RedInvoiceCreateRequest req) {
        return Result.ok(invoiceService.createRed(req));
    }

    @PostMapping("/{id}/void")
    @PreAuthorize("hasAuthority('fin:invoice:void')")
    public Result<FinInvoice> voidInvoice(@PathVariable Long id) {
        return Result.ok(invoiceService.voidInvoice(id));
    }
}
