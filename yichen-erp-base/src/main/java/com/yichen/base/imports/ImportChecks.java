package com.yichen.base.imports;

import java.math.BigDecimal;
import java.util.List;

/**
 * 「文件合理性检查」的公共动作（M93 设计 §5.4 第 ② 类）。
 *
 * <p>这类检查<b>只在导入侧</b>：前端控件本来就在兜（{@code el-input-number :min="0"}、
 * {@code maxlength}、下拉枚举），HTTP 接口层面从来没有——手工新建传 {@code purchasePrice = -1}
 * 现在也能存进去。v1 不把这些搬进 Service，避免改动既有接口行为。
 *
 * <p>它们只往 {@code issues} 里追加、不抛异常，让一行的问题能一次报全。
 */
public final class ImportChecks {

    private ImportChecks() {
    }

    /** 字符串不超列宽：DDL 会静默截断或抛 500，都不如导入前说清 */
    public static void length(List<String> issues, String label, String value, int max) {
        if (value != null && value.length() > max) {
            issues.add(label + "长度 " + value.length() + " 超过上限 " + max);
        }
    }

    public static void nonNegative(List<String> issues, String label, BigDecimal value) {
        if (value != null && value.signum() < 0) {
            issues.add(label + "不能为负数");
        }
    }

    /** 整数范围；{@code null} 视为「没填」，不算错（由各自的默认值兜底） */
    public static void range(List<String> issues, String label, Integer value, int min, int max) {
        if (value != null && (value < min || value > max)) {
            issues.add(label + "必须在 " + min + "~" + max + " 之间");
        }
    }

    /** 空值兜底成 0：DDL 是 {@code NOT NULL DEFAULT 0}，显式给 0 比依赖 DB 默认值清楚 */
    public static BigDecimal orZero(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}
