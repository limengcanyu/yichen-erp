package com.yichen.base.imports;

import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 主数据导入内核（M93）：一份实现供物料 / 客户 / 供应商共用。
 *
 * <p>固定顺序（设计 §4）：
 * <ol>
 *   <li>读表头 → 缺必需列整份拒绝（用户用错模板时第一秒就告诉他，别等 5000 行报 5000 条错）</li>
 *   <li>读全部数据行（超 {@link ExcelImportReader#MAX_ROWS} 拒绝）</li>
 *   <li>批量查已存在的编码（500 一批 IN，不是 5000 次单查）</li>
 *   <li>spec 预取外键翻译</li>
 *   <li>逐行 map + 字段校验 + 文件内编码查重，<b>有错的行不进库</b></li>
 *   <li>一行都没错才落库；{@code dryRun} 只跑校验不写</li>
 * </ol>
 *
 * <p>「有错」的语义是<b>整份拒绝</b>（设计 D7）：5000 行里错 1 行就一行都不写，
 * 用户可以改完重导，而不会出现「一半进了一半没进」这种查不出来的状态。
 */
@Slf4j
@Service
public class ImportKernel {

    /**
     * @param in     上传的 xlsx
     * @param spec   主数据声明
     * @param dryRun true 只校验不写库
     */
    public <T> ImportResult run(InputStream in, ImportSpec<T> spec, boolean dryRun) {
        long start = System.currentTimeMillis();
        try (ExcelImportReader reader = new ExcelImportReader(in)) {
            List<String> headers = reader.headers();
            requireHeaders(headers, spec);
            List<String> ignored = new ArrayList<>();
            Set<String> declared = new HashSet<>();
            for (ImportColumn c : spec.columns()) {
                declared.add(c.header());
            }
            for (String h : headers) {
                if (!declared.contains(h)) {
                    ignored.add(h);
                }
            }
            List<ImportRow> rows = reader.rows(ExcelImportReader.MAX_ROWS);
            if (rows.isEmpty()) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "第一个工作表里没有数据行（第 2 行起为数据），请使用下载的模板填写后重试");
            }

            ImportResult result = new ImportResult();
            result.setDryRun(dryRun);
            result.setTotal(rows.size());
            result.getIgnoredColumns().addAll(new LinkedHashSet<>(ignored));
            if (!ignored.isEmpty()) {
                log.info("导入{}：忽略未声明的列 {}", spec.name(), ignored);
            }

            List<String> codes = new ArrayList<>();
            for (ImportRow row : rows) {
                String code = row.get(spec.codeHeader());
                if (code != null) {
                    codes.add(code);
                }
            }
            Set<String> existing = codes.isEmpty() ? Set.of() : spec.existingCodes(codes);
            ImportContext ctx = spec.prefetch(rows);

            List<T> entities = new ArrayList<>();
            Set<Integer> failedRows = new HashSet<>();
            Map<String, Integer> firstRowByCode = new HashMap<>();

            for (ImportRow row : rows) {
                int rowNum = row.rowNum();
                int errorBefore = result.getTotalErrors();
                String code = row.get(spec.codeHeader());

                if (code != null) {
                    if (existing.contains(code)) {
                        result.addError(rowNum, spec.codeHeader(), "编码「" + code + "」已存在，不能重复导入");
                    }
                    Integer firstRow = firstRowByCode.putIfAbsent(code, rowNum);
                    if (firstRow != null) {
                        // 两行都给错误并互指行号：只报后一行，用户改完后一行再来一次还是撞
                        result.addError(rowNum, spec.codeHeader(), "与第 " + firstRow + " 行编码重复");
                        result.addError(firstRow, spec.codeHeader(), "与第 " + rowNum + " 行编码重复");
                        failedRows.add(firstRow);
                    }
                }

                T entity = null;
                try {
                    entity = spec.map(row, ctx);
                    for (String issue : spec.checkFields(entity)) {
                        result.addError(rowNum, null, issue);
                    }
                } catch (RowError e) {
                    result.addError(e.rowNum(), e.column(), e.getMessage());
                }

                if (result.getTotalErrors() > errorBefore) {
                    failedRows.add(rowNum);
                } else {
                    entities.add(entity);
                }
            }

            result.setFailed(failedRows.size());
            if (!failedRows.isEmpty()) {
                log.info("导入{}校验未通过：共 {} 行、{} 行有问题、{} 条错误，未写入任何数据（耗时 {}ms）",
                        spec.name(), rows.size(), failedRows.size(), result.getTotalErrors(),
                        System.currentTimeMillis() - start);
                return result;
            }

            if (dryRun) {
                result.setWillCreate(entities.size());
            } else {
                for (T entity : entities) {
                    spec.insert(entity);
                }
                result.setCreated(entities.size());
            }
            log.info("导入{}完成：{} 行，写入 {} 行，dryRun={}，耗时 {}ms",
                    spec.name(), rows.size(), result.getCreated(), dryRun, System.currentTimeMillis() - start);
            return result;
        } catch (IOException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "读取上传文件失败：" + e.getMessage());
        }
    }

    /**
     * 缺必需列整份拒绝，并把「文件里有什么列」一并告诉用户——他多半是下错了模板或改了表头。
     */
    private void requireHeaders(List<String> headers, ImportSpec<?> spec) {
        Set<String> present = new HashSet<>(headers);
        List<String> missing = new ArrayList<>();
        for (ImportColumn c : spec.columns()) {
            if (c.required() && !present.contains(c.header())) {
                missing.add(c.header());
            }
        }
        if (!missing.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "缺少必需列：" + String.join("、", missing) + "。请下载「" + spec.name()
                            + "导入模板」按表头填写（当前文件表头：" + String.join("、", headers) + "）");
        }
    }
}
