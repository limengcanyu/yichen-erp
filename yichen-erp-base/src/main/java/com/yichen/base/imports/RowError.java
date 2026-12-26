package com.yichen.base.imports;

/**
 * 行级错误：某一行某一列不合法（M93）。
 *
 * <p>是 {@link RuntimeException} 而不是 {@code BusinessException}——它的生命周期只到内核为止：
 * 内核捕获后转成 {@link ImportError} 放进错误清单，继续处理下一行。真正抛给用户的是
 * 「一次事务内所有错误」的汇总（见 {@code ImportKernel}）。
 */
public class RowError extends RuntimeException {

    private final int rowNum;
    private final String column;

    public RowError(int rowNum, String column, String message) {
        super(message);
        this.rowNum = rowNum;
        this.column = column;
    }

    public static RowError of(ImportRow row, String column, String message) {
        return new RowError(row.rowNum(), column, message);
    }

    public int rowNum() {
        return rowNum;
    }

    /** 出错的列名；整行性问题（如「与第 N 行重复」）为 null */
    public String column() {
        return column;
    }
}
