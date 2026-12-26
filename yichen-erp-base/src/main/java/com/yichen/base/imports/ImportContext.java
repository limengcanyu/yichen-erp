package com.yichen.base.imports;

import java.util.List;

/**
 * 预取上下文（M93）：编码型外键的批量翻译结果。
 *
 * <p>5000 行如果每行都查一次「默认供应商编码是否存在」「业务员登录名是否存在」，就是上万次 SQL。
 * 所以内核先读完全部行，调 {@link ImportSpec#prefetch} 一次性翻译好，再逐行 {@link ImportSpec#map}。
 *
 * <p>接口本身是空标记：具体形状由每个 spec 自己定义（物料装「供应商编码 → id」、客户装
 * 「登录名 → id」、供应商什么都不需要）。内核只负责透传，不认识里面的内容。
 */
public interface ImportContext {

    /** 不需要任何预取时的空上下文 */
    ImportContext EMPTY = new ImportContext() {
        @Override
        public String toString() {
            return "ImportContext.EMPTY";
        }
    };

    /** 预取需要读的行数上限提示（内核保证不会超过 5000） */
    default int hintRowCount(List<ImportRow> rows) {
        return rows == null ? 0 : rows.size();
    }
}
