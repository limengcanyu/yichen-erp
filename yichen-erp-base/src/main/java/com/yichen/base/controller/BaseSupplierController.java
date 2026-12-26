package com.yichen.base.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.imports.ImportResult;
import com.yichen.base.imports.MasterDataImportService;
import com.yichen.base.service.SupplierService;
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
 * 供应商管理
 *
 * <p>M93 起业务逻辑与校验在 {@link SupplierService}（Excel 导入要复用同一套规则），
 * 本类只做参数编排。
 */
@RestController
@RequestMapping("/api/v1/base/suppliers")
@RequiredArgsConstructor
public class BaseSupplierController {

    private final SupplierService supplierService;
    private final MasterDataImportService importService;

    @GetMapping
    public Result<IPage<BaseSupplier>> list(@RequestParam(defaultValue = "1") long pageNum,
                                            @RequestParam(defaultValue = "20") long pageSize,
                                            @RequestParam(required = false) String keyword,
                                            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime updatedTimeAfter) {
        return Result.ok(supplierService.page(pageNum, pageSize, keyword, updatedTimeAfter));
    }

    @PostMapping
    public Result<BaseSupplier> create(@RequestBody BaseSupplier supplier) {
        return Result.ok(supplierService.create(supplier));
    }

    @PutMapping("/{id}")
    public Result<Void> update(@PathVariable Long id, @RequestBody BaseSupplier supplier) {
        supplierService.update(id, supplier);
        return Result.ok();
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        supplierService.delete(id);
        return Result.ok();
    }

    /** 下载导入模板（M93）：两个 sheet，数据 sheet 只有表头 */
    @GetMapping("/import-template")
    @PreAuthorize("hasAuthority('base:supplier:import')")
    public ResponseEntity<byte[]> importTemplate() {
        return importService.template(MasterDataImportService.Kind.SUPPLIER);
    }

    /** Excel 导入（M93）：{@code dryRun=true} 只校验不写库 */
    @PostMapping("/import")
    @PreAuthorize("hasAuthority('base:supplier:import')")
    public Result<ImportResult> importData(@RequestParam("file") MultipartFile file,
                                           @RequestParam(defaultValue = "false") boolean dryRun) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请选择要导入的 xlsx 文件");
        }
        return Result.ok(dryRun
                ? importService.preview(MasterDataImportService.Kind.SUPPLIER, file.getInputStream())
                : importService.commit(MasterDataImportService.Kind.SUPPLIER, file.getInputStream()));
    }
}
