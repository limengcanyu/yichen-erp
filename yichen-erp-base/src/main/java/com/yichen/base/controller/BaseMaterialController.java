package com.yichen.base.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.imports.ImportResult;
import com.yichen.base.imports.MasterDataImportService;
import com.yichen.base.service.MaterialService;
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
 * 物料管理
 *
 * <p>M93 起业务逻辑与校验在 {@link MaterialService}（Excel 导入要复用同一套规则），
 * 本类只做参数编排。
 */
@RestController
@RequestMapping("/api/v1/base/materials")
@RequiredArgsConstructor
public class BaseMaterialController {

    private final MaterialService materialService;
    private final MasterDataImportService importService;

    @GetMapping
    public Result<IPage<BaseMaterial>> list(@RequestParam(defaultValue = "1") long pageNum,
                                            @RequestParam(defaultValue = "20") long pageSize,
                                            @RequestParam(required = false) String keyword,
                                            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime updatedTimeAfter) {
        return Result.ok(materialService.page(pageNum, pageSize, keyword, updatedTimeAfter));
    }

    @PostMapping
    public Result<BaseMaterial> create(@RequestBody BaseMaterial material) {
        return Result.ok(materialService.create(material));
    }

    @PutMapping("/{id}")
    public Result<Void> update(@PathVariable Long id, @RequestBody BaseMaterial material) {
        materialService.update(id, material);
        return Result.ok();
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        materialService.delete(id);
        return Result.ok();
    }

    /** 下载导入模板（M93）：两个 sheet，数据 sheet 只有表头 */
    @GetMapping("/import-template")
    @PreAuthorize("hasAuthority('base:material:import')")
    public ResponseEntity<byte[]> importTemplate() {
        return importService.template(MasterDataImportService.Kind.MATERIAL);
    }

    /**
     * Excel 导入（M93）：{@code dryRun=true} 只校验不写库。
     * <p>行级错误仍返回 200，靠 {@code ImportResult.failed} 判断；文件级错误抛 10001。
     */
    @PostMapping("/import")
    @PreAuthorize("hasAuthority('base:material:import')")
    public Result<ImportResult> importData(@RequestParam("file") MultipartFile file,
                                           @RequestParam(defaultValue = "false") boolean dryRun) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请选择要导入的 xlsx 文件");
        }
        return Result.ok(dryRun
                ? importService.preview(MasterDataImportService.Kind.MATERIAL, file.getInputStream())
                : importService.commit(MasterDataImportService.Kind.MATERIAL, file.getInputStream()));
    }
}
