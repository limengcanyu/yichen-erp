package com.yichen.base.imports;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 一次导入的结果（M93）。
 *
 * <p><b>有行级错误时 HTTP 仍是 200、code 仍是 0</b>，靠 {@link #getFailed()} 判断是否真的写入——
 * 这不矛盾：错误明细必须结构化回传，而 {@code Result} 的 data 是唯一通道；若改成抛异常，
 * 前端只能收到一句话，没法给用户一张「第几行第几列出错」的表。
 * 文件级错误（不是 xlsx / 缺必需列 / 超 5000 行 / 没有数据行）仍然抛 10001。
 */
public class ImportResult {

    /** 错误明细回传上限：5000 行全错时响应体不能是 30MB */
    public static final int MAX_ERRORS = 200;

    private int total;
    private int created;
    private int willCreate;
    private int failed;
    private boolean dryRun;
    private int totalErrors;
    private boolean errorsTruncated;
    private List<ImportError> errors = new ArrayList<>();
    private final Set<String> ignoredColumns = new LinkedHashSet<>();

    /** 收集一条错误；超上限只累加计数 */
    public void addError(int rowNum, String column, String message) {
        totalErrors++;
        if (errors.size() < MAX_ERRORS) {
            errors.add(new ImportError(rowNum, column, message));
        } else {
            errorsTruncated = true;
        }
    }

    public int getTotal() {
        return total;
    }

    public void setTotal(int total) {
        this.total = total;
    }

    public int getCreated() {
        return created;
    }

    public void setCreated(int created) {
        this.created = created;
    }

    public int getWillCreate() {
        return willCreate;
    }

    public void setWillCreate(int willCreate) {
        this.willCreate = willCreate;
    }

    public int getFailed() {
        return failed;
    }

    public void setFailed(int failed) {
        this.failed = failed;
    }

    public boolean isDryRun() {
        return dryRun;
    }

    public void setDryRun(boolean dryRun) {
        this.dryRun = dryRun;
    }

    public int getTotalErrors() {
        return totalErrors;
    }

    public void setTotalErrors(int totalErrors) {
        this.totalErrors = totalErrors;
    }

    public boolean isErrorsTruncated() {
        return errorsTruncated;
    }

    public void setErrorsTruncated(boolean errorsTruncated) {
        this.errorsTruncated = errorsTruncated;
    }

    public List<ImportError> getErrors() {
        return errors;
    }

    public void setErrors(List<ImportError> errors) {
        this.errors = errors;
    }

    public Set<String> getIgnoredColumns() {
        return ignoredColumns;
    }
}
