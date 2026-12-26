package com.yichen.base.imports;

/**
 * 导入模板的一列（M93）。
 *
 * <p>{@code hint} 与 {@code example} 只用于模板的「填写说明」sheet，不参与解析——
 * 示例值刻意放在说明 sheet 而不是数据 sheet：留在数据 sheet 的示例会被用户当数据导进来，
 * 而且它过得了校验（编码看起来像真的）。
 *
 * @param header   表头文案，必须与页面表头同词（坑 178 的推广）
 * @param required 是否必需；缺必需列 -> 整份拒绝
 * @param kind     解析类型：TEXT 原样、MONEY 去千分位与 ¥ 后按 BigDecimal、INTEGER 按整数
 * @param hint     取值说明（模板 sheet2）
 * @param example  示例值（模板 sheet2）
 */
public record ImportColumn(String header, boolean required, Kind kind, String hint, String example) {

    public enum Kind { TEXT, MONEY, INTEGER }

    public ImportColumn {
        if (header == null || header.isBlank()) {
            throw new IllegalArgumentException("导入列名不能为空");
        }
        if (kind == null) {
            kind = Kind.TEXT;
        }
    }

    public static ImportColumn text(String header, boolean required, String hint, String example) {
        return new ImportColumn(header, required, Kind.TEXT, hint, example);
    }

    public static ImportColumn money(String header, String hint, String example) {
        return new ImportColumn(header, false, Kind.MONEY, hint, example);
    }

    public static ImportColumn integer(String header, String hint, String example) {
        return new ImportColumn(header, false, Kind.INTEGER, hint, example);
    }
}
