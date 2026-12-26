package com.yichen.base.imports;

import com.yichen.common.excel.ExcelExporter;
import com.yichen.common.excel.ExcelResponse;
import com.yichen.common.excel.ExportColumn;
import com.yichen.common.excel.ExportRow;
import com.yichen.common.excel.ExportSheet;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 三类主数据导入的统一入口（M93）。
 *
 * <p>为什么不是「每个 Service 各加 preview/commit 两个方法」：那会是 6 个只差一个枚举的方法，
 * 而且 CRUD Service 会平白依赖 Excel 与事务语义。这里只做<b>分派 + 事务 + 模板</b>，
 * 业务校验仍留在各自的 Service（{@code checkFields}）。
 *
 * <p><b>{@code @Transactional} 只挂 {@link #commit}</b>（设计 §6.1）：注解在方法进入时生效，
 * 挂在带 {@code dryRun} 参数的方法上一次条件判断根本不起作用——所以拆成两个方法，
 * 而不是在一个方法里 {@code if (dryRun)}。
 */
@Service
public class MasterDataImportService {

    public enum Kind {
        MATERIAL, CUSTOMER, SUPPLIER
    }

    private final ImportKernel kernel;
    private final MaterialImportSpec materialSpec;
    private final CustomerImportSpec customerSpec;
    private final SupplierImportSpec supplierSpec;

    public MasterDataImportService(ImportKernel kernel,
                                   MaterialImportSpec materialSpec,
                                   CustomerImportSpec customerSpec,
                                   SupplierImportSpec supplierSpec) {
        this.kernel = kernel;
        this.materialSpec = materialSpec;
        this.customerSpec = customerSpec;
        this.supplierSpec = supplierSpec;
    }

    /**
     * 只校验不写库（无事务）。
     * <p>仍会跑「批量查重 + 逐行校验」——否则「编码已存在」这类错误 dryRun 就报不出来，
     * 校验就没意义了。
     */
    public ImportResult preview(Kind kind, InputStream in) {
        return switch (kind) {
            case MATERIAL -> kernel.run(in, materialSpec, true);
            case CUSTOMER -> kernel.run(in, customerSpec, true);
            case SUPPLIER -> kernel.run(in, supplierSpec, true);
        };
    }

    /** 真实导入：整份在一个事务里，有一行错就一行都不写 */
    @Transactional(rollbackFor = Exception.class)
    public ImportResult commit(Kind kind, InputStream in) {
        return switch (kind) {
            case MATERIAL -> kernel.run(in, materialSpec, false);
            case CUSTOMER -> kernel.run(in, customerSpec, false);
            case SUPPLIER -> kernel.run(in, supplierSpec, false);
        };
    }

    /**
     * 导入模板：两个 sheet。
     * <p><b>数据 sheet 只有表头</b>，示例值放「填写说明」——留在数据 sheet 的示例会被用户当数据导进来，
     * 而且它过得了校验（编码看起来像真的）。
     */
    public ResponseEntity<byte[]> template(Kind kind) {
        ImportSpec<?> spec = switch (kind) {
            case MATERIAL -> materialSpec;
            case CUSTOMER -> customerSpec;
            case SUPPLIER -> supplierSpec;
        };

        List<ExportColumn> dataColumns = new ArrayList<>();
        List<ExportRow> guideRows = new ArrayList<>();
        for (ImportColumn c : spec.columns()) {
            dataColumns.add(new ExportColumn(c.header(), widthOf(c.header()), ExportColumn.Kind.TEXT));
            guideRows.add(ExportRow.of(c.header(), c.required() ? "必填" : "选填",
                    c.hint() == null ? "" : c.hint(), c.example() == null ? "" : c.example()));
        }

        ExportSheet data = ExportSheet.of("数据", "", dataColumns, List.of(), List.of());
        ExportSheet guide = ExportSheet.of("填写说明", spec.name() + "导入说明",
                List.of("「数据」sheet 的表头不要改名、不要增删列；数据从第 2 行开始填，最多 "
                        + ExcelImportReader.MAX_ROWS + " 行。",
                        "有任何一行不合法，整份都不会写入——改完再导一次即可。"),
                List.of(new ExportColumn("列名", 20, ExportColumn.Kind.TEXT),
                        new ExportColumn("是否必填", 10, ExportColumn.Kind.TEXT),
                        new ExportColumn("填写说明", 52, ExportColumn.Kind.TEXT),
                        new ExportColumn("示例", 22, ExportColumn.Kind.TEXT)),
                guideRows, List.of());

        return ExcelResponse.of(ExcelExporter.write(data, guide), ExcelResponse.filename(spec.name() + "导入模板"));
    }

    /** 列宽按表头字符数估：中文按 2 个字符宽，再留点余量 */
    private static int widthOf(String header) {
        int width = 0;
        for (char ch : header.toCharArray()) {
            width += ch > 0x7F ? 2 : 1;
        }
        return Math.max(12, Math.min(30, width + 6));
    }
}
