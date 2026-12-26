package com.yichen.base.imports;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 导入文件里的一行（M93）：按<b>表头名</b>索引取值 + Excel 物理行号。
 *
 * <p>取值规则（设计 D3）：{@link ExcelImportReader} 已经按单元格类型取到「原始值的字符串」并做了
 * 基础清洗（trim、全角空格→半角、空串→null）；本类只负责「文本 → 目标类型」的转换，
 * 转换失败抛 {@link RowError}（带列名，用户能定位）。
 *
 * <p><b>本类不做「必填 / 长度 / 非负」校验</b>——那些交给 {@code spec.checkFields} 一次报全，
 * 否则一行里编码为空、价格超长只能报第一个，用户得改一轮导一轮。
 */
public final class ImportRow {

    private final int rowNum;
    private final Map<String, String> values;

    ImportRow(int rowNum, Map<String, String> values) {
        this.rowNum = rowNum;
        this.values = new LinkedHashMap<>(values);
    }

    /** Excel 里的物理行号（1 基，表头是第 1 行）——报错要用这个，用户才能对着表格找 */
    public int rowNum() {
        return rowNum;
    }

    public Map<String, String> values() {
        return values;
    }

    /** 表头里没有这列、或该行此列为空，都返回 null */
    public String get(String header) {
        String raw = values.get(header);
        return raw == null || raw.isBlank() ? null : raw;
    }

    /**
     * 金额/数量：容忍千分位逗号、￥/¥ 与中间空格——用户常从别处复制带格式的数字。
     *
     * <p>只在 MONEY 列做这种清洗，<b>不能全局去逗号</b>：备注里的「A, B」是真的逗号。
     * 结果统一保留 4 位小数（与 {@code DECIMAL(18,4)} 对齐），不依赖 DB 的隐式四舍五入。
     */
    public BigDecimal decimal(String header, int scale) {
        String raw = get(header);
        if (raw == null) {
            return null;
        }
        String cleaned = raw.replace(",", "").replace("¥", "").replace("￥", "")
                .replace("\u00A0", "").replace(" ", "");
        if (cleaned.isEmpty()) {
            return null;
        }
        try {
            return new BigDecimal(cleaned).setScale(scale, RoundingMode.HALF_UP);
        } catch (NumberFormatException e) {
            throw RowError.of(this, header, "「" + raw + "」不是有效数字");
        }
    }

    public Integer integer(String header) {
        String raw = get(header);
        if (raw == null) {
            return null;
        }
        // 用户可能在数字后面带单位（「30 天」「30天」）
        String cleaned = raw.replace(",", "").replace(" ", "")
                .replaceAll("(?i)(天|days?|次|个)$", "");
        if (cleaned.isEmpty()) {
            return null;
        }
        try {
            return new BigDecimal(cleaned).intValueExact();
        } catch (ArithmeticException | NumberFormatException e) {
            throw RowError.of(this, header, "「" + raw + "」不是有效整数");
        }
    }

    /**
     * 枚举列：接受代码值或中文别名（大小写不敏感）。
     * <p>用户是从页面抄词进表格的，页面显示「按批次」而库里存 {@code LOT}——只认代码值会让人反复失败。
     *
     * @param aliases 中文别名 → 代码值；同时接受代码值本身
     */
    public String enumValue(String header, Map<String, String> aliases, String defaultValue) {
        String raw = get(header);
        if (raw == null) {
            return defaultValue;
        }
        String key = raw.trim();
        if (aliases.containsKey(key)) {
            return aliases.get(key);
        }
        for (String code : aliases.values()) {
            if (code.equalsIgnoreCase(key)) {
                return code;
            }
        }
        throw RowError.of(this, header, "「" + raw + "」不是有效取值，可选：" + String.join(" / ", aliases.keySet()));
    }

    /** 该行是否全空（全空行已在 reader 里被跳过，这里给 spec 兜底用） */
    public boolean isBlank() {
        return values.values().stream().allMatch(v -> v == null || v.isBlank());
    }

    /** 供 reader 组装 */
    static ImportRow of(int rowNum, Map<String, String> values) {
        return new ImportRow(rowNum, values);
    }
}
