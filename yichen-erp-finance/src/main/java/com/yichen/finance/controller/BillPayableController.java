package com.yichen.finance.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.finance.dto.BillPayableActionRequest;
import com.yichen.finance.dto.BillPayableSaveRequest;
import com.yichen.finance.entity.FinBillPayable;
import com.yichen.finance.entity.FinPayable;
import com.yichen.finance.service.BillPayableService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;

/**
 * 应付票据（M80）：开票登记 + 到期付款 / 退票。
 *
 * <p>权限三档：{@code fin:bill-payable} 页面与查询、{@code fin:bill-payable:create} 开票、
 * {@code fin:bill-payable:action} 两个动作（D10）。</p>
 *
 * <p>没有 DELETE：开票即记账，凭证生成后单据不能消失（D6）。</p>
 */
@RestController
@RequestMapping("/api/v1/finance/bill-payables")
@RequiredArgsConstructor
public class BillPayableController {

    private final BillPayableService billService;

    @GetMapping
    @PreAuthorize("hasAuthority('fin:bill-payable')")
    public Result<IPage<FinBillPayable>> page(@RequestParam(defaultValue = "1") long pageNum,
                                              @RequestParam(defaultValue = "20") long pageSize,
                                              @RequestParam(required = false) String status,
                                              @RequestParam(required = false) String keyword,
                                              @RequestParam(required = false) Long supplierId,
                                              @RequestParam(required = false)
                                              @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dueFrom,
                                              @RequestParam(required = false)
                                              @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dueTo,
                                              @RequestParam(required = false) Boolean onlyOverdue) {
        return Result.ok(billService.page(pageNum, pageSize, status, keyword, supplierId, dueFrom, dueTo,
                onlyOverdue));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('fin:bill-payable')")
    public Result<FinBillPayable> detail(@PathVariable Long id) {
        return Result.ok(billService.detail(id));
    }

    /** 开票抽屉的「可核销应付」下拉：同供应商、未结 > 0 */
    @GetMapping("/payable-options")
    @PreAuthorize("hasAuthority('fin:bill-payable')")
    public Result<List<FinPayable>> payableOptions(@RequestParam(required = false) Long supplierId) {
        return Result.ok(billService.payableOptions(supplierId));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('fin:bill-payable:create')")
    public Result<FinBillPayable> create(@RequestBody BillPayableSaveRequest req) {
        return Result.ok(billService.create(req));
    }

    /** 到期付款：借 2201 / 贷 1002 */
    @PostMapping("/{id}/pay")
    @PreAuthorize("hasAuthority('fin:bill-payable:action')")
    public Result<FinBillPayable> pay(@PathVariable Long id, @RequestBody BillPayableActionRequest req) {
        return Result.ok(billService.pay(id, req));
    }

    /** 退票：借 2201 / 贷 2202，并新开一张 BILL_PAYABLE_DISHONOR 应付 */
    @PostMapping("/{id}/dishonor")
    @PreAuthorize("hasAuthority('fin:bill-payable:action')")
    public Result<FinBillPayable> dishonor(@PathVariable Long id, @RequestBody BillPayableActionRequest req) {
        return Result.ok(billService.dishonor(id, req));
    }
}
