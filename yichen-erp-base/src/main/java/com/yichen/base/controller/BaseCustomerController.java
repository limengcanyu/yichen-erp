package com.yichen.base.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.base.dto.CustomerBatchUpdateRequest;
import com.yichen.base.dto.CustomerBatchUpdateResult;
import com.yichen.base.dto.CustomerCreditRequest;
import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.imports.ImportResult;
import com.yichen.base.imports.MasterDataImportService;
import com.yichen.base.service.CustomerBatchUpdateService;
import com.yichen.base.service.CustomerService;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.Result;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.time.LocalDateTime;

/**
 * 客户管理
 *
 * <p>M93 起业务逻辑与校验在 {@link CustomerService}（Excel 导入要复用同一套规则：
 * 编码/名称必填、账期 0~365、业务员必须存在），本类只做参数编排。
 */
@RestController
@RequestMapping("/api/v1/base/customers")
@RequiredArgsConstructor
public class BaseCustomerController {

    private final CustomerService customerService;
    private final CustomerBatchUpdateService batchUpdateService;
    private final MasterDataImportService importService;

    @GetMapping
    public Result<IPage<BaseCustomer>> list(@RequestParam(defaultValue = "1") long pageNum,
                                            @RequestParam(defaultValue = "20") long pageSize,
                                            @RequestParam(required = false) String keyword,
                                            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime updatedTimeAfter) {
        return Result.ok(customerService.page(pageNum, pageSize, keyword, updatedTimeAfter));
    }

    @PostMapping
    public Result<BaseCustomer> create(@RequestBody BaseCustomer customer) {
        return Result.ok(customerService.create(customer));
    }

    @PutMapping("/{id}")
    public Result<Void> update(@PathVariable Long id, @RequestBody BaseCustomer customer) {
        customerService.update(id, customer);
        return Result.ok();
    }

    /**
     * 信用额度调整（M47）：只改「额度 / 超额动作 / 逾期阈值」三列。
     * <p>不碰 {@code creditDays}——账期属于 M38 的口径，改它会影响应收 due_date 的生成，
     * 必须走客户编辑（PUT /{id}）这条完整校验路径。
     */
    @PutMapping("/{id}/credit")
    @PreAuthorize("hasAnyAuthority('base:customer', 'sales:credit:edit')")
    public Result<Void> updateCredit(@PathVariable Long id, @RequestBody CustomerCreditRequest req) {
        customerService.updateCredit(id, req);
        return Result.ok();
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        customerService.delete(id);
        return Result.ok();
    }

    /**
     * 批量变更（M94）：选中多行改<b>一个</b>字段，全成或全败。
     *
     * <p>能改 {@code creditDays}（上面 {@code /credit} 刻意不改）：本端点属于「主数据批量编辑」，
     * 与 {@code PUT /{id}} 同一族、走同一套校验（{@code validateCreditDays} / {@code validateSalesman}）；
     * 而 {@code /credit} 是「信用额度调整」这一特定动作，权限语义是 {@code sales:credit:edit}。
     *
     * <p>权限码单独一个：一次改 200 条与改 1 条风险不是一个量级（design §1.4）。
     */
    @PostMapping("/batch-update")
    @PreAuthorize("hasAuthority('base:customer:batch-update')")
    public Result<CustomerBatchUpdateResult> batchUpdate(@RequestBody CustomerBatchUpdateRequest req) {
        return Result.ok(batchUpdateService.execute(req));
    }

    /** 下载导入模板（M93）：两个 sheet，数据 sheet 只有表头 */
    @GetMapping("/import-template")
    @PreAuthorize("hasAuthority('base:customer:import')")
    public ResponseEntity<byte[]> importTemplate() {
        return importService.template(MasterDataImportService.Kind.CUSTOMER);
    }

    /** Excel 导入（M93）：{@code dryRun=true} 只校验不写库 */
    @PostMapping("/import")
    @PreAuthorize("hasAuthority('base:customer:import')")
    public Result<ImportResult> importData(@RequestParam("file") MultipartFile file,
                                           @RequestParam(defaultValue = "false") boolean dryRun) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请选择要导入的 xlsx 文件");
        }
        return Result.ok(dryRun
                ? importService.preview(MasterDataImportService.Kind.CUSTOMER, file.getInputStream())
                : importService.commit(MasterDataImportService.Kind.CUSTOMER, file.getInputStream()));
    }
}
