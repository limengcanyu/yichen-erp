package com.yichen.finance.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.finance.dto.BillActionRequest;
import com.yichen.finance.dto.BillReceivableSaveRequest;
import com.yichen.finance.entity.FinBillReceivable;
import com.yichen.finance.entity.FinPayable;
import com.yichen.finance.entity.FinReceivable;
import com.yichen.finance.service.BillReceivableService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;

/**
 * 应收票据（M79）：收票登记 + 托收 / 贴现 / 背书 / 拒付。
 *
 * <p>权限只有三档（D8）：{@code fin:bill} 页面与查询、{@code fin:bill:create} 收票、
 * {@code fin:bill:action} 四个动作——三种 10001 语义不同的错误合成一档动作权限，
 * 不再按动作各拆一个码（票少、动作低频，管理成本大于收益）。</p>
 *
 * <p>没有 DELETE：收票即记账，凭证生成后单据不能消失（D6）。</p>
 */
@RestController
@RequestMapping("/api/v1/finance/bill-receivables")
@RequiredArgsConstructor
public class BillReceivableController {

    private final BillReceivableService billService;

    @GetMapping
    @PreAuthorize("hasAuthority('fin:bill')")
    public Result<IPage<FinBillReceivable>> page(@RequestParam(defaultValue = "1") long pageNum,
                                                 @RequestParam(defaultValue = "20") long pageSize,
                                                 @RequestParam(required = false) String status,
                                                 @RequestParam(required = false) String keyword,
                                                 @RequestParam(required = false) Long customerId,
                                                 @RequestParam(required = false)
                                                 @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dueFrom,
                                                 @RequestParam(required = false)
                                                 @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dueTo,
                                                 @RequestParam(required = false) Boolean onlyOverdue) {
        return Result.ok(billService.page(pageNum, pageSize, status, keyword, customerId, dueFrom, dueTo,
                onlyOverdue));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('fin:bill')")
    public Result<FinBillReceivable> detail(@PathVariable Long id) {
        return Result.ok(billService.detail(id));
    }

    /** 收票抽屉的「可核销应收」下拉：同客户、未结 > 0 */
    @GetMapping("/receivable-options")
    @PreAuthorize("hasAuthority('fin:bill')")
    public Result<List<FinReceivable>> receivableOptions(@RequestParam(required = false) Long customerId) {
        return Result.ok(billService.receivableOptions(customerId));
    }

    /** 背书弹窗的「可抵付应付」下拉：同供应商、未结 > 0 */
    @GetMapping("/payable-options")
    @PreAuthorize("hasAuthority('fin:bill')")
    public Result<List<FinPayable>> payableOptions(@RequestParam(required = false) Long supplierId) {
        return Result.ok(billService.payableOptions(supplierId));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('fin:bill:create')")
    public Result<FinBillReceivable> create(@RequestBody BillReceivableSaveRequest req) {
        return Result.ok(billService.create(req));
    }

    /** 托收：借 1002 / 贷 1121 */
    @PostMapping("/{id}/collect")
    @PreAuthorize("hasAuthority('fin:bill:action')")
    public Result<FinBillReceivable> collect(@PathVariable Long id, @RequestBody BillActionRequest req) {
        return Result.ok(billService.collect(id, req));
    }

    /** 贴现：借 1002 实收 + 借 6604 贴现息 / 贷 1121 票面 */
    @PostMapping("/{id}/discount")
    @PreAuthorize("hasAuthority('fin:bill:action')")
    public Result<FinBillReceivable> discount(@PathVariable Long id, @RequestBody BillActionRequest req) {
        return Result.ok(billService.discount(id, req));
    }

    /** 背书抵付应付：借 2202 / 贷 1121，同时核销一张应付 */
    @PostMapping("/{id}/endorse")
    @PreAuthorize("hasAuthority('fin:bill:action')")
    public Result<FinBillReceivable> endorse(@PathVariable Long id, @RequestBody BillActionRequest req) {
        return Result.ok(billService.endorse(id, req));
    }

    /** 拒付 / 退票：借 1122 / 贷 1121，并新开一张 BILL_DISHONOR 应收 */
    @PostMapping("/{id}/dishonor")
    @PreAuthorize("hasAuthority('fin:bill:action')")
    public Result<FinBillReceivable> dishonor(@PathVariable Long id, @RequestBody BillActionRequest req) {
        return Result.ok(billService.dishonor(id, req));
    }
}
