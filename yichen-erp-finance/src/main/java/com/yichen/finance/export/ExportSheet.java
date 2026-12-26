package com.yichen.finance.export;

import java.util.ArrayList;
import java.util.List;

/**
 * 一个导出 sheet（M92）。
 *
 * <p>排版由内核统一决定，调用方只给数据：
 * <pre>
 * 第 1 行   大标题（跨全部列合并，14pt 粗体居中）
 * 第 2..n 行 说明行（每条一行，跨列合并，9pt 灰字）
 * 之后      表头行（粗体 + 灰底 + 四边框 + 冻结）
 * 之后      rows（分组标题 / 数据 / 小计，样式由 {@link ExportRow} 指定）
 * 末尾      footers（合计行，加粗 + 上边框）
 * </pre>
 *
 * <p>sheet 名会被 {@link #sanitizeName} 清洗：Excel 限 31 字符且禁 {@code : \ / ? * [ ]}。
 */
public final class ExportSheet {

    private final String name;
    private final String title;
    private final List<String> notes;
    private final List<ExportColumn> columns;
    private final List<ExportRow> rows;
    private final List<ExportRow> footers;

    private ExportSheet(String name, String title, List<String> notes, List<ExportColumn> columns,
                        List<ExportRow> rows, List<ExportRow> footers) {
        this.name = sanitizeName(name);
        this.title = title == null ? "" : title;
        this.notes = notes == null ? List.of() : List.copyOf(notes);
        this.columns = columns == null ? List.of() : List.copyOf(columns);
        this.rows = rows == null ? List.of() : List.copyOf(rows);
        this.footers = footers == null ? List.of() : List.copyOf(footers);
    }

    public static ExportSheet of(String name, String title, List<ExportColumn> columns,
                                 List<ExportRow> rows, List<ExportRow> footers) {
        return new ExportSheet(name, title, null, columns, rows, footers);
    }

    public static ExportSheet of(String name, String title, List<String> notes, List<ExportColumn> columns,
                                 List<ExportRow> rows, List<ExportRow> footers) {
        return new ExportSheet(name, title, notes, columns, rows, footers);
    }

    /** Excel sheet 名规范化：替换非法字符并截断到 31 字符（空名给 {@code Sheet}）。 */
    static String sanitizeName(String raw) {
        if (raw == null || raw.isBlank()) {
            return "Sheet";
        }
        String cleaned = raw.replaceAll("[:\\\\/?*\\[\\]]", "_").trim();
        if (cleaned.isEmpty()) {
            return "Sheet";
        }
        return cleaned.length() > 31 ? cleaned.substring(0, 31) : cleaned;
    }

    public String getName() {
        return name;
    }

    public String getTitle() {
        return title;
    }

    public List<String> getNotes() {
        return notes;
    }

    public List<ExportColumn> getColumns() {
        return columns;
    }

    public List<ExportRow> getRows() {
        return rows;
    }

    public List<ExportRow> getFooters() {
        return footers;
    }

    /** 便捷构造：给一组说明行（期间、口径、筛选条件），避免调用方到处 {@code List.of(...)}。 */
    public static List<String> notes(String... lines) {
        List<String> out = new ArrayList<>();
        for (String line : lines) {
            if (line != null && !line.isBlank()) {
                out.add(line);
            }
        }
        return out;
    }
}
