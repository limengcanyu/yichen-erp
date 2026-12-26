package com.yichen.base.imports;

import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.service.SupplierService;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * 供应商导入声明（M93 设计 §5.3，8 列 / 2 列必填）。
 *
 * <p>没有编码型外键，{@link #prefetch} 直接返回空上下文——顺带证明内核不依赖「每份 spec 都有外键」。
 */
@Component
public class SupplierImportSpec implements ImportSpec<BaseSupplier> {

    private static final List<ImportColumn> COLUMNS = List.of(
            ImportColumn.text("供应商编码", true, "租户内唯一，最长 64 字符", "S-001"),
            ImportColumn.text("供应商名称", true, "最长 128 字符", "鑫达五金厂"),
            ImportColumn.text("联系人", false, "最长 64 字符", "李四"),
            ImportColumn.text("电话", false, "最长 32 字符", "13900000000"),
            ImportColumn.text("邮箱", false, "最长 128 字符", "lisi@example.com"),
            ImportColumn.text("地址", false, "最长 256 字符", "河南省南阳市高新区"),
            ImportColumn.integer("账期(天)", "0~365；空 = 30（0 表示现结）", "30"),
            ImportColumn.text("备注", false, "最长 500 字符", ""));

    private final SupplierService supplierService;

    public SupplierImportSpec(SupplierService supplierService) {
        this.supplierService = supplierService;
    }

    @Override
    public String name() {
        return "供应商";
    }

    @Override
    public String codeHeader() {
        return "供应商编码";
    }

    @Override
    public List<ImportColumn> columns() {
        return COLUMNS;
    }

    @Override
    public ImportContext prefetch(List<ImportRow> rows) {
        return ImportContext.EMPTY;
    }

    @Override
    public BaseSupplier map(ImportRow row, ImportContext ctx) {
        BaseSupplier s = new BaseSupplier();
        s.setCode(row.get("供应商编码"));
        s.setName(row.get("供应商名称"));
        s.setContact(row.get("联系人"));
        s.setPhone(row.get("电话"));
        s.setEmail(row.get("邮箱"));
        s.setAddress(row.get("地址"));
        Integer days = row.integer("账期(天)");
        s.setCreditDays(days == null ? 30 : days);
        s.setRemark(row.get("备注"));
        s.setStatus("ENABLED");
        return s;
    }

    @Override
    public List<String> checkFields(BaseSupplier s) {
        List<String> issues = new ArrayList<>(supplierService.checkFields(s));
        ImportChecks.length(issues, "供应商编码", s.getCode(), 64);
        ImportChecks.length(issues, "供应商名称", s.getName(), 128);
        ImportChecks.length(issues, "联系人", s.getContact(), 64);
        ImportChecks.length(issues, "电话", s.getPhone(), 32);
        ImportChecks.length(issues, "邮箱", s.getEmail(), 128);
        ImportChecks.length(issues, "地址", s.getAddress(), 256);
        ImportChecks.length(issues, "备注", s.getRemark(), 500);
        ImportChecks.range(issues, "账期(天)", s.getCreditDays(), 0, 365);
        return issues;
    }

    @Override
    public void insert(BaseSupplier entity) {
        supplierService.insertAfterBatchCheck(entity);
    }

    @Override
    public Set<String> existingCodes(Collection<String> codes) {
        return supplierService.existingCodes(codes);
    }
}
