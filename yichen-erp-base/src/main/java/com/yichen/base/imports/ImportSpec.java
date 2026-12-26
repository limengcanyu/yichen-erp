package com.yichen.base.imports;

import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * 一份主数据的导入声明（M93）。
 *
 * <p>内核管「读文件 / 表头匹配 / 行数 / 错误收集 / 批量查重 / 事务外逐条写」，
 * spec 只声明「有哪些列、一行怎么变成实体、实体有什么业务约束」——三份 spec 各约 60 行，
 * 不做三份 500 行的复制粘贴。
 *
 * @param <T> 目标实体
 */
public interface ImportSpec<T> {

    /** 中文名：物料 / 客户 / 供应商，用于提示文案与模板文件名 */
    String name();

    /** 业务唯一键所在的表头名（"物料编码"），内核据此批量查重 */
    String codeHeader();

    /** 列定义，顺序即模板列顺序 */
    List<ImportColumn> columns();

    /**
     * 第一趟：批量翻译编码型外键（供应商编码 → id、登录名 → id）。
     * <p>没有外键的 spec 直接返回 {@link ImportContext#EMPTY}。
     */
    ImportContext prefetch(List<ImportRow> rows);

    /**
     * 第二趟：一行 → 实体。
     * <p>外键从 {@code ctx} 取；取不到（编码不存在）就抛 {@link RowError}，内核记错并继续下一行。
     */
    T map(ImportRow row, ImportContext ctx) throws RowError;

    /**
     * 字段级业务校验（不查库）：返回全部问题。
     * <p>实现里先调对应 Service 的 {@code checkFields}，再补本 spec 自己的「文件合理性检查」
     * （长度、非负、整数范围）。
     */
    List<String> checkFields(T entity);

    /** 落库：内核在无错误时逐条调用（dryRun 不调用） */
    void insert(T entity);

    /** 批量查已存在的编码：由内核在逐行校验前调一次 */
    Set<String> existingCodes(Collection<String> codes);
}
