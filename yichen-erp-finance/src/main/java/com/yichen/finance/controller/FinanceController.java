package com.yichen.finance.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.finance.dto.BalanceSheetView;
import com.yichen.finance.dto.CashFlowView;
import com.yichen.finance.dto.OpeningArapRequest;
import com.yichen.finance.dto.OpeningArapView;
import com.yichen.finance.dto.OpeningBalanceRequest;
import com.yichen.finance.dto.OpeningBalanceView;
import com.yichen.finance.dto.SubjectBalanceRow;
import com.yichen.finance.dto.VoucherDetailResponse;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.export.ExcelExporter;
import com.yichen.finance.export.ExcelResponse;
import com.yichen.finance.export.ReportExportAssembler;
import com.yichen.finance.service.BalanceSheetService;
import com.yichen.finance.service.CashFlowService;
import com.yichen.finance.service.FinanceService;
import com.yichen.finance.service.OpeningArapService;
import com.yichen.finance.service.OpeningBalanceService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * 财务凭证查询/冲销 + 科目余额表（记账由业务审核自动触发，不开放手工建单）
 */
@RestController
@RequestMapping("/api/v1/finance")
@RequiredArgsConstructor
public class FinanceController {

    private final FinanceService financeService;
    private final OpeningBalanceService openingBalanceService;
    private final OpeningArapService openingArapService;
    private final BalanceSheetService balanceSheetService;
    private final CashFlowService cashFlowService;

    @GetMapping("/vouchers")
    @PreAuthorize("hasAuthority('fin:voucher')")
    public Result<IPage<FinVoucher>> list(@RequestParam(defaultValue = "1") long pageNum,
                                          @RequestParam(defaultValue = "20") long pageSize,
                                          @RequestParam(required = false) String keyword,
                                          @RequestParam(required = false) String bizType,
                                          @RequestParam(required = false) String status) {
        return Result.ok(financeService.page(pageNum, pageSize, keyword, bizType, status));
    }

    @GetMapping("/vouchers/{id}")
    @PreAuthorize("hasAuthority('fin:voucher')")
    public Result<VoucherDetailResponse> detail(@PathVariable Long id) {
        return Result.ok(financeService.detail(id));
    }

    @PostMapping("/vouchers/{id}/void")
    @PreAuthorize("hasAuthority('fin:voucher:void')")
    public Result<Void> voidVoucher(@PathVariable Long id) {
        financeService.voidVoucher(id);
        return Result.ok();
    }

    @GetMapping("/reports/subject-balance")
    @PreAuthorize("hasAuthority('fin:report')")
    public Result<List<SubjectBalanceRow>> subjectBalance(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return Result.ok(financeService.subjectBalance(from, to));
    }

    /** 资产负债表（M35-A）：期末 / 年初两列，资产 = 负债 + 所有者权益 */
    @GetMapping("/reports/balance-sheet")
    @PreAuthorize("hasAuthority('fin:report')")
    public Result<BalanceSheetView> balanceSheet(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return Result.ok(balanceSheetService.build(date));
    }

    /** 现金流量表（M36，直接法）：三节 + 净增加额 + 期初期末现金，from 必填 */
    @GetMapping("/reports/cash-flow")
    @PreAuthorize("hasAuthority('fin:report')")
    public Result<CashFlowView> cashFlow(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        // from 不设 required：缺参时由 Service 给出「请指定报表起始日 from」，
        // 而不是被 Spring 抛 MissingServletRequestParameterException 兜成系统内部错误
        return Result.ok(cashFlowService.report(from, to));
    }

    /** 资产负债表导出（M92）：与查询同一个 Service，页面所见即导出所得 */
    @GetMapping("/reports/balance-sheet/export")
    @PreAuthorize("hasAuthority('fin:report')")
    public ResponseEntity<byte[]> exportBalanceSheet(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        BalanceSheetView view = balanceSheetService.build(date);
        byte[] bytes = ExcelExporter.write(ReportExportAssembler.balanceSheet(view));
        return ExcelResponse.of(bytes, ExcelResponse.filename("资产负债表", String.valueOf(view.getDate())));
    }

    /** 现金流量表导出（M92）：一个文件两个 sheet（直接法 + 补充资料间接法） */
    @GetMapping("/reports/cash-flow/export")
    @PreAuthorize("hasAuthority('fin:report')")
    public ResponseEntity<byte[]> exportCashFlow(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        CashFlowView view = cashFlowService.report(from, to);
        byte[] bytes = ExcelExporter.write(ReportExportAssembler.cashFlow(view).toArray(new com.yichen.finance.export.ExportSheet[0]));
        return ExcelResponse.of(bytes, ExcelResponse.filename("现金流量表",
                String.valueOf(view.getFrom()), String.valueOf(view.getTo())));
    }

    // ---------------------------------------------------------------- 期初余额（M34）

    @GetMapping("/opening")
    @PreAuthorize("hasAuthority('fin:opening')")
    public Result<OpeningBalanceView> opening() {
        return Result.ok(openingBalanceService.view());
    }

    /** 可录期初的科目（资产/负债/所有者权益，已启用） */
    @GetMapping("/opening/subjects")
    @PreAuthorize("hasAuthority('fin:opening')")
    public Result<List<Map<String, Object>>> openingSubjects() {
        return Result.ok(openingBalanceService.selectableSubjects());
    }

    /** 录入或重建期初：整体替换，旧的期初凭证与分录逻辑删除 */
    @PostMapping("/opening")
    @PreAuthorize("hasAuthority('fin:opening:write')")
    public Result<OpeningBalanceView> saveOpening(@RequestBody OpeningBalanceRequest req) {
        return Result.ok(openingBalanceService.save(req));
    }

    // ---------------------------------------------------------------- 期初往来明细（M55）

    /** 期初应收/应付明细：落未清项（biz_type=ARAP_OPENING），与期初凭证 1122/2202 对账只提示差额 */
    @GetMapping("/opening/arap")
    @PreAuthorize("hasAuthority('fin:opening')")
    public Result<OpeningArapView> openingArap() {
        return Result.ok(openingArapService.view());
    }

    /** 录入或重建期初往来：全量替换；已核销的行不允许重建 */
    @PostMapping("/opening/arap")
    @PreAuthorize("hasAuthority('fin:opening:write')")
    public Result<OpeningArapView> saveOpeningArap(@RequestBody OpeningArapRequest req) {
        return Result.ok(openingArapService.save(req));
    }
}
