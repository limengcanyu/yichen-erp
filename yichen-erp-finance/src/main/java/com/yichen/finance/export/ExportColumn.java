package com.yichen.finance.export;

/**
 * 导出一列的定义（M92）。
 *
 * <p>{@code widthChars} 是「字符数」，Excel 的列宽单位是 1/256 字符，内核里乘 256。
 * 宽度按「表头 + 最长值 + 一点余量」估，别照表头长度给——{@code 22.0000} 这种值比表头「原价」长得多。
 *
 * <p>{@code Kind} 决定单元格类型与数字格式，不决定业务含义：
 * <ul>
 *   <li>{@code TEXT} —— 字符串，左对齐（科目名、往来单位、摘要）</li>
 *   <li>{@code MONEY} —— {@code BigDecimal} 写成<b>数值</b>单元格 + {@code #,##0.00}（财务要在 Excel 里继续算）</li>
 *   <li>{@code INTEGER} —— {@code Integer}/{@code Long} 写成数值 + {@code #,##0}</li>
 *   <li>{@code DATE} —— {@code LocalDate} 写成日期单元格 + {@code yyyy-mm-dd}</li>
 * </ul>
 */
public record ExportColumn(String header, int widthChars, Kind kind) {

    public enum Kind { TEXT, MONEY, INTEGER, DATE }

    public ExportColumn {
        if (header == null || header.isBlank()) {
            throw new IllegalArgumentException("列名不能为空");
        }
        if (widthChars <= 0) {
            throw new IllegalArgumentException("列宽必须为正：" + header);
        }
        // Excel 单列上限 255 字符，超了 setColumnWidth 会被静默截断，这里直接夹住
        if (widthChars > 255) {
            widthChars = 255;
        }
        if (kind == null) {
            kind = Kind.TEXT;
        }
    }

    public static ExportColumn text(String header, int widthChars) {
        return new ExportColumn(header, widthChars, Kind.TEXT);
    }

    public static ExportColumn money(String header, int widthChars) {
        return new ExportColumn(header, widthChars, Kind.MONEY);
    }

    public static ExportColumn integer(String header, int widthChars) {
        return new ExportColumn(header, widthChars, Kind.INTEGER);
    }

    public static ExportColumn date(String header, int widthChars) {
        return new ExportColumn(header, widthChars, Kind.DATE);
    }
}
