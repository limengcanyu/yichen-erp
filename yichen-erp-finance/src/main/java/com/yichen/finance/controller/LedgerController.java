package com.yichen.finance.controller;

import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.Result;
import com.yichen.finance.dto.GeneralLedgerView;
import com.yichen.finance.dto.LedgerView;
import com.yichen.finance.dto.SubjectOptionView;
import com.yichen.finance.export.ExcelExporter;
import com.yichen.finance.export.ExcelResponse;
import com.yichen.finance.export.ExportSheet;
import com.yichen.finance.export.ReportExportAssembler;
import com.yichen.finance.service.LedgerService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * 科目明细账 / 总账 / 科目列表 / 凭证类型字典（M74），全部只读。
 *
 * <p>权限复用 {@code fin:report}（与科目余额表、资产负债表、现金流量表、利润表同一码）：
 * 新开权限码还要补角色授权，而这两个账与余额表同属「财务报表」语义（{@code docs/general-ledger-design.md} D10）。</p>
 */
@RestController
@RequestMapping("/api/v1/finance")
@RequiredArgsConstructor
public class LedgerController {

    private final LedgerService ledgerService;

    /** 科目明细账：期初 + 逐笔 + 本期/本年合计 + 期末，另给 `to` 之后的未来凭证条数 */
    @GetMapping("/reports/ledger")
    @PreAuthorize("hasAuthority('fin:report')")
    public Result<LedgerView> ledger(
            @RequestParam String subjectCode,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(defaultValue = "false") boolean includeChildren) {
        return Result.ok(ledgerService.detail(requireCode(subjectCode), from, to, includeChildren));
    }

    /** 总账：单科目按月，区间内每个自然月都出行（无发生额也出），未结月份标 partial */
    @GetMapping("/reports/general-ledger")
    @PreAuthorize("hasAuthority('fin:report')")
    public Result<GeneralLedgerView> generalLedger(
            @RequestParam String subjectCode,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(defaultValue = "false") boolean includeChildren) {
        return Result.ok(ledgerService.general(requireCode(subjectCode), from, to, includeChildren));
    }

    /** 明细账导出（M92）：期初 + 逐笔 + 本期/本年合计 + 期末，全部按查询同参生成 */
    @GetMapping("/reports/ledger/export")
    @PreAuthorize("hasAuthority('fin:report')")
    public ResponseEntity<byte[]> exportLedger(
            @RequestParam String subjectCode,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(defaultValue = "false") boolean includeChildren) {
        LedgerView view = ledgerService.detail(requireCode(subjectCode), from, to, includeChildren);
        byte[] bytes = ExcelExporter.write(ReportExportAssembler.ledger(view));
        return ExcelResponse.of(bytes, ExcelResponse.filename("明细账", view.getSubjectCode(),
                String.valueOf(view.getYearFrom()), String.valueOf(view.getYearTo())));
    }

    /** 总账导出（M92）：单科目按月，未结月份带「（未结）」标记 */
    @GetMapping("/reports/general-ledger/export")
    @PreAuthorize("hasAuthority('fin:report')")
    public ResponseEntity<byte[]> exportGeneralLedger(
            @RequestParam String subjectCode,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(defaultValue = "false") boolean includeChildren) {
        GeneralLedgerView view = ledgerService.general(requireCode(subjectCode), from, to, includeChildren);
        byte[] bytes = ExcelExporter.write(ReportExportAssembler.generalLedger(view));
        return ExcelResponse.of(bytes, ExcelResponse.filename("总账", view.getSubjectCode(),
                String.valueOf(view.getFrom()), String.valueOf(view.getTo())));
    }

    /** 全部会计科目（含停用），供明细账的科目下拉；不含逻辑删除行 */
    @GetMapping("/subjects")
    @PreAuthorize("hasAuthority('fin:report')")
    public Result<List<SubjectOptionView>> subjects() {
        return Result.ok(ledgerService.subjects());
    }

    /** 凭证业务类型字典：凭证列表页与明细账页共用同一份（后端唯一来源，D14） */
    @GetMapping("/voucher-biz-types")
    @PreAuthorize("hasAnyAuthority('fin:voucher','fin:report')")
    public Result<List<Map<String, String>>> voucherBizTypes() {
        return Result.ok(ledgerService.bizTypes());
    }

    /** 缺参时给 10001 而不是让空串走到「科目不存在」（两者对用户是不同的事） */
    private String requireCode(String subjectCode) {
        if (!StringUtils.hasText(subjectCode)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请指定科目编码 subjectCode");
        }
        return subjectCode.trim();
    }
}
