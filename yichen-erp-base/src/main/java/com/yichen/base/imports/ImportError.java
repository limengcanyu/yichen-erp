package com.yichen.base.imports;

/**
 * 一条导入错误（M93）：行号 + 列名 + 原因。
 *
 * @param rowNum Excel 物理行号（1 基，表头是第 1 行）
 * @param column 出错的列；整行性问题为 null
 * @param message 给用户看的原因
 */
public record ImportError(int rowNum, String column, String message) {

    /** 前端表格直接展示这一列，省得自己拼 */
    public String display() {
        return "第 " + rowNum + " 行" + (column == null ? "" : "「" + column + "」") + "：" + message;
    }
}
